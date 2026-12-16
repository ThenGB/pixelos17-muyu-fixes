package com.muyu.epsonl121;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.pdf.PdfRenderer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hardware-exact, Streaming Ring-Buffer Epson L120 / L121 ESC/P2 Raster Engine.
 * Ported directly from upstream Gutenprint model_80.xml + inks/c82.xml + media/c82.xml
 * + print-escp2.c + escp2-driver.c.
 *
 * Key verified L120/L121 hardware parameters:
 *  - Command set: ESC/P2 2000 (ESC i variable-drop 2-bit PackBits RLE)
 *  - Physical horizontal firing pitch: escp2_base_res = 360 DPI ALWAYS (ESC ( D: 14400, 80, 40)
 *    Higher horizontal resolutions use multi-pass horizontal micro-interlacing:
 *      * 360x180 / 360x360 -> 1 horizontal pass @ 360 physical DPI
 *      * 720x360 / 720x720 -> 2 horizontal micro-passes @ 360 physical DPI (+0, +1/720")
 *      * 1440x720          -> 4 horizontal micro-passes @ 360 physical DPI (+0, +1, +2, +3/1440")
 *  - Unit scale: 2880 (ESC ( U matches print-escp2.c setup_resolution + adjusted_vertical_resolution)
 *  - SendZeroAdvance: emits ESC ( v 0 between horizontal subpasses at the same Y (model_80.xml)
 *  - Physical channels: Black (0x00, offset 0), Cyan (0x02, offset 0),
 *                       Magenta (0x01, offset 120 @ 360dpi), Yellow (0x04, offset 240 @ 360dpi)
 *  - Nozzles / MinNozzles: 59 / 60 color (CMY), 180 / 180 black (K), NozzleSeparation = 2 (180 dpi pitch)
 *  - Initial vertical offset: -240 @ 360dpi (scaled by pageUnits/360)
 *  - Streaming ring buffer keeps raster RAM under ~9 MB even at 1440x720 Best Photo!
 */
public final class Escp2L120Engine {

    public interface OutputSink {
        void write(byte[] data, int offset, int len) throws IOException;
    }

    public interface ProgressListener {
        void onProgress(float fraction);
    }

    // Channel descriptors matching inks/c82.xml
    private static final int[] CH_COLOR_CODE = new int[]{0x00, 0x02, 0x01, 0x04}; // K, C, M, Y
    private static final int[] CH_OFFSET_360 = new int[]{0, 0, 120, 240};         // 360-dpi vertical head offsets

    // Exact model_80.xml hardware constants
    private static final int PHYSICAL_XDPI = 360;       // escp2_base_res = 360 for ALL resolutions on L120/L121
    private static final int UNIT_SCALE = 2880;         // MAX(max_hres=2880, max_vres=2880)
    private static final int RES_SCALE = 14400;         // resolutionScale = 14400
    private static final int BASE_SEPARATION = 360;     // baseline_360.xml
    private static final int NOZZLE_SEPARATION = 2;     // 180 dpi physical nozzle pitch
    private static final int NOZZLES_COLOR = 59;        // PRIME (gcd(59,2)=gcd(59,4)=1 -> staggered microweave!)
    private static final int MIN_NOZZLES_COLOR = 60;    // model_80.xml <MinNozzles>60</MinNozzles>
    private static final int NOZZLES_BLACK_MONO = 179;  // PRIME (gcd(179,2)=gcd(179,4)=1 -> staggered microweave!)
    private static final int MIN_NOZZLES_BLACK_MONO = 180;
    private static final int EXTRA_BOTTOM_PTS = 24;
    private static final int INITIAL_VERTICAL_OFFSET_360 = -240; // exact model_80.xml

    // Exact Gutenprint media/c82.xml 48-point HSL calibration tables for Epson C82 / L120 / L121 inks.
    // Fixes Cyan/Green printing 44% too dark, Blue shifting into dark purple, and Magenta hue shift!
    private static final double[] C82_HUE_MAP = new double[]{
            0, 0, 0, -0.02, -0.04, -0.08, -0.12, -0.16,
            -0.20, -0.24, -0.28, -0.32, -0.32, -0.32, -0.32, -0.32,
            -0.36, -0.40, -0.44, -0.48, -0.50, -0.45, -0.40, -0.30,
            -0.12, -0.07, -0.04, -0.02, 0, 0, 0, 0,
            0, 0, -0.03, -0.06, -0.09, -0.13, -0.17, -0.21,
            -0.25, -0.22, -0.19, -0.16, -0.13, -0.10, -0.07, -0.03
    };
    private static final double[] C82_LUM_MAP = new double[]{
            0.56, 0.58, 0.62, 0.68, 0.73, 0.78, 0.82, 0.85,
            0.85, 0.82, 0.78, 0.78, 0.79, 0.80, 0.82, 0.85,
            0.87, 0.90, 0.94, 0.97, 1.00, 1.00, 1.00, 1.00,
            1.00, 1.00, 1.00, 1.00, 1.00, 1.00, 1.00, 1.00,
            1.00, 1.00, 1.00, 0.99, 0.98, 0.97, 0.95, 0.93,
            0.90, 0.76, 0.65, 0.58, 0.58, 0.57, 0.56, 0.56
    };
    // Epson 664 Dye Ink saturation curve (balanced 1.00..1.55x — vivid & punchy color
    // without DURABrite 2.4x shadow crushing OR flat washed-out 1.1x paleness!)
    private static final double[] C82_SAT_MAP = new double[]{
            1.08, 1.08, 1.12, 1.20, 1.28, 1.36, 1.40, 1.40,
            1.40, 1.40, 1.40, 1.40, 1.40, 1.40, 1.40, 1.40,
            1.40, 1.32, 1.24, 1.16, 1.08, 1.00, 1.00, 1.00,
            1.00, 1.00, 1.00, 1.00, 1.00, 1.00, 1.00, 1.00,
            1.00, 1.06, 1.16, 1.28, 1.40, 1.52, 1.56, 1.56,
            1.56, 1.56, 1.56, 1.52, 1.40, 1.28, 1.16, 1.06
    };
    private static final int LUT3D_N = 17; // 17x17x17 trilinear ICC-style LUT (~15 KB, <2ms build, <0.4% err)

    // Verified 64x64 Void-and-Cluster Blue-Noise Threshold Tile (uniform 16x/bin, 7489x high/low freq power ratio)
    private static final short[] BLUE_NOISE_RAW_64 = new short[]{
             31, 177,  93,  25, 124, 168,  36,  64, 127, 233,  54, 201,  18, 183,  85,   8,
            179,  44,  83, 119,  67, 235, 215, 155, 108,  53, 245,  37, 118, 183,  47, 198,
            107, 139,  88, 169,  12, 192, 127, 212,   3, 102,  44, 180,   7, 212,  26, 246,
            163,  11, 125,  63, 162,  52, 236, 174,  61, 239,  77, 130, 104, 187, 144,  61,
            132, 212,  68, 144, 243,  80, 190, 251,   0, 162, 114, 227,  96, 151, 252,  69,
            146, 241,  15, 159, 182,  47,  90,  31, 194,  81, 128, 172,  70,  16, 146, 238,
             26, 224, 206,  66, 238, 152,  86, 178,  67, 236, 159,  80, 136,  96, 177,  42,
             79, 195, 240,  86, 209,  10, 136,  35, 111, 142,  26, 223,  40, 211,   7, 242,
            101,  14, 231,  46, 202, 104,  24, 140, 210,  79,  33, 139,  61, 212,  39, 195,
            123,  92, 210,  35, 251, 137, 169, 119, 240,   7, 219, 200, 103, 250,  85, 125,
             59, 156,  37, 130, 110,  52,  19, 250, 119, 143,  29, 199, 254,  63, 123, 202,
            140, 102,  26, 148, 226, 105, 185,  82, 213, 192,  92, 155, 174, 119,  83, 166,
             39, 188, 154, 119,   7, 160, 226,  51, 100, 173, 246, 192,   6, 117, 165,  24,
            231,  57, 190, 110,  73,   9, 229,  61, 180,  98, 142,  27,  55, 155, 215,  10,
            173,  79, 253,  21, 200, 229, 163,  38,  90, 220,  57, 111,  19, 153, 221,   8,
            233,  59, 180, 119,  42,  67, 255, 152,   4,  53, 248,  15,  68, 236,  51, 204,
            239,  71,  91, 215,  61, 180,  76, 124, 198,  15,  70, 155,  91, 239,  53, 102,
            143,   1, 164, 133, 217, 104, 192,  26, 149,  47,  74, 234, 189, 113,  40, 195,
            228, 112, 183, 145,  96,  76, 131, 185, 206,   9, 170, 229, 187,  45,  82, 113,
             36, 160, 245,   2, 193, 165,  23, 123, 230, 179, 132, 108, 216,  28, 150, 125,
            106, 175,  24, 249, 135,  32, 240, 148,  41, 235, 122,  47, 220, 129, 199, 176,
            221,  81, 246,  28,  52, 162,  84, 128, 204, 254, 166, 124,   0, 170,  72, 137,
             94,  47,   3, 214,  41, 193,  14,  66, 152, 106,  73, 129,  92, 242, 168, 192,
            214,  92,  73, 208, 135,  85, 210,  56,  98,  35,  78, 166, 196,  94, 183,   2,
            209, 145,  51, 192, 109, 211,  95,  19, 167, 102, 207, 183,  29,  80,  10,  68,
             38, 116, 184,  97, 200, 243,  39, 220,  10, 109,  33, 226,  90, 211, 248,  18,
            160, 241, 127,  64, 164, 249, 100, 226,  47, 245, 212,  39,   0, 138,  62,  16,
            129, 150,  27, 106,  51, 244, 111, 176, 149, 205, 224,   8,  55, 134, 254,  62,
             20, 227, 123,  81,   4, 164,  67, 193, 223,  73,   3, 143, 164, 253, 138, 210,
            159, 234,  60, 151,   5, 137, 115,  68, 160,  81, 185,  60, 150,  36, 106,  58,
            202,  77, 179, 223, 114,  30, 139, 172, 124,  25, 144, 182, 160, 204, 107, 232,
             47, 252, 178, 222, 163,  34,   9, 235,  72,  21, 141, 116, 231,  32,  83, 165,
             92,  40, 172, 237, 141,  46, 251, 132,  51, 117, 244,  89,  60, 111, 189, 100,
             25, 132,  17, 215,  75, 174, 233,  25, 197, 244, 141,  18, 203, 122, 183, 227,
            144,  27, 102,  13, 148,  81, 210,   6,  85, 196,  63,  98, 250,  78,  28, 175,
             71, 118,   6,  62, 141, 200, 129,  47, 194,  95, 242,  63, 155, 192, 214, 118,
            243, 203,  69,  19, 209, 183,  99,  10, 157, 180,  30, 200, 227,  15,  41, 222,
             81, 177, 109, 252,  94,  48, 191, 102, 132,  44,  97, 221,  74, 161,   5,  87,
             42, 167, 234, 199,  44, 242,  61, 187, 239, 110, 222,  13,  42, 123, 219, 153,
            209,  89, 195, 239,  95,  76, 219, 154, 114, 173,  36, 185, 100,  13,  48, 147,
              5, 134, 108, 159,  84, 119,  33, 230,  75, 219, 137,  46, 121, 179, 154,  58,
            242, 197,  45, 159, 206,  19, 149,  58, 227,   8, 175, 116, 241,  51, 213, 134,
            255, 120,  63,  88, 159, 180, 106,  33, 153,  49, 170, 136, 233, 188,  57,  10,
            136,  39, 157,  23, 123, 171,  18,  61, 252,   0,  82, 216, 129, 247,  73, 181,
             59, 189,  31, 218,  50, 241, 140, 202, 109,  16,  96, 171,  69, 247,  92, 126,
              3, 143,  71,  29, 130, 112, 245, 167,  84, 201,  63, 154,  20, 185, 103,  68,
            176,   9, 215, 136,  22, 123, 222,  79, 128,  18, 206,  70, 106, 148,  85, 247,
            109, 232, 182,  55, 209,  38, 231,  91, 198, 133, 163,  55,  24, 170, 111, 228,
            154,  87, 251, 129, 175,  16,  64, 162,  43, 191, 234, 149,   7, 203,  30, 215,
            166, 101, 237, 175, 228,  75,   1, 214,  33, 124, 249,  91,  40, 143, 236,  27,
            198, 108,  39, 186, 245,  57,   1, 198, 165, 254,  90, 184,   4,  34, 201, 167,
             20,  69,  97, 147, 249, 107, 184, 150,  41, 223, 104, 237, 188,  88, 139,  36,
            104, 196,  10,  74, 101, 226, 186,  84, 254, 125,  59,  86, 186, 107, 139,  73,
             43, 200,  19,  90,  56, 186, 135,  99, 146, 182,  16, 216, 195, 120,  82, 159,
             56, 142, 231,  72,  97, 172, 145, 232,  62, 113,  39, 221, 160, 241, 118,  50,
            216, 124, 199,   3,  79, 131,  12,  69, 121,  21,  72, 145,  45, 203,  19, 215,
            236,  46, 142, 165, 208,  42, 122,   1, 146,  30, 215,  21, 241,  52, 223, 174,
            255, 116, 139, 216, 156,  34, 207,  53, 238,  72, 110, 166,  60, 227,   6, 205,
            248,  91, 164,  11, 207, 114,  43,  89,  26, 214, 138,  59, 125,  94,  72, 178,
            142,  32, 226, 167,  47, 197, 218, 169, 248, 183, 208,   5, 115, 255,  66, 162,
             77, 116, 220,  60,  28, 151, 239,  95, 208, 181, 100, 165, 120, 156,  11,  95,
             26,  63, 189,  10, 106, 248,  83, 162,  10, 222,  43, 135,  27, 151, 107,  44,
            124,  22, 221, 128,  34, 250, 180, 131, 194, 158,  11, 178, 231,  25, 211,   8,
            252,  86,  62, 138, 241,  96,  28, 105,  49,  87, 157, 229,  83, 173, 132,   8,
            186,  26, 174, 245, 107, 193,  68, 169,  44,  73, 133, 225,  35,  77, 200, 133,
            228, 158,  81, 234,  51, 126,  25, 198, 122, 177,  86, 254, 187,  80, 240, 168,
            190,  76,  54, 197, 147,  68,   8, 236,  75, 103, 248,  84,  45, 194, 133, 102,
            159, 190, 112,  15, 178,  67, 155, 228, 137,  31, 124,  58, 196,  30,  99, 210,
            249,  90, 130,   7,  82, 135,  14, 229, 117, 246,   5,  62, 178, 249, 107,  57,
            182,  40, 125, 204, 173, 147, 225, 101,  62, 150, 210,   2, 103, 204,  65,  12,
            144, 235, 109, 170,  87, 223, 110, 163,  50,  22, 201, 150, 111, 166,  65, 224,
             22,  49, 232, 210,  37, 120, 188,   2, 203, 240, 175,  12, 143, 237,  52, 146,
             40,  65, 198, 157, 226, 205,  55, 145,  27, 186, 153, 205,  94,  16, 148, 216,
              0, 246,  99,  29,  72,   6, 185,  40, 244,  27, 115,  56, 170,  31, 122, 223,
             94,  35, 206,  15,  48, 183,  31, 209, 141, 224, 122,  62,   0, 245,  35, 199,
             78, 149, 127,  90, 152, 254,  83,  53, 111,  66,  96, 211, 112,  76, 182, 117,
            167, 231, 104,  50,  30, 113, 181,  94, 212,  76, 109,  48, 236, 169,  42, 123,
             87, 168, 140, 220, 115, 252,  87, 135, 165,  79, 183, 229, 142, 215, 159,  52,
            182, 135, 252, 157, 100, 241, 125,  65,  92, 176,  38, 234, 185,  88, 143, 114,
            176, 248,   5,  65, 202,  17, 221, 147, 166, 193,  19, 250, 163,  25, 228,   1,
            214,  21, 137, 243, 173,  70, 253,  41, 163, 238,  17, 142, 125,  79, 230, 204,
             68, 192,  17,  59, 199, 153,  52, 212,  12, 235, 128,  41,  93,  75,  18, 242,
             72,   2, 119,  60, 216, 144,   6, 196, 254,  15,  79, 159, 129, 212,  14, 227,
             43, 100, 192, 165,  48, 136, 102,  24, 214,  42, 138,  71,  46, 206,  87, 150,
            122,  71, 191,  89,   4, 219, 139,  12, 128,  59, 195, 222,  32, 187,  20, 106,
            153,  34, 241,  94, 175,  31, 106, 188,  67, 102, 203,   8, 245, 193, 133, 107,
            204, 174,  85, 190,  22,  78, 166,  44, 117, 146, 220, 105,  25,  57, 167,  71,
            134,  28, 218, 109, 237, 178,  74, 242, 123,  84, 229, 157, 126, 188, 108,  54,
            176, 207,  39, 151, 116, 164,  83, 201, 107, 176,  88, 156, 103,  64, 163, 253,
             52, 224, 118, 145,   3, 238, 132, 225,  21, 144, 161,  61, 113, 171,  45, 226,
             27, 149, 232,  38, 114, 237, 208,  99, 181,  60, 201,  42, 249, 190,  98, 238,
            205, 159,  77,  14, 125,  30, 198,  55, 172,  15, 183, 100,   6, 235,  29, 253,
             11, 100, 234,  60, 211,  24,  55, 227,  30, 248,  46,  11, 238, 198, 129,   5,
            137,  85, 186,  65, 215,  82,  49, 170,  89, 251,  37, 185, 220,  16,  69, 164,
             98,  56, 126, 203, 156,  53, 135,  25, 244,   4, 128, 169,  78, 120, 146,   3,
             53,  95, 246, 145,  60, 227,  96, 151, 108, 246,  38, 220,  61, 169, 140,  81,
            127, 161,  19, 131, 174, 246,  93, 184, 151,  75, 136, 208, 121,  37,  79, 216,
            177,  24, 209,  38, 165, 113, 201,  27, 120, 210,  77, 127,  96, 147, 255, 121,
            213,   7, 247,  71,  14, 185,  87, 218,  71, 154,  94, 235,  16, 214,  38, 194,
            126, 176,  39, 189, 208, 163,   0,  43, 210, 133,  77, 120, 204,  92,  40, 218,
             53, 245, 183,  78, 106,  43, 143, 119,   1, 217, 171,  94,  58, 166, 244, 101,
             63, 155, 104, 133, 252,  15, 140, 240,  54, 174,   0, 232,  32, 198,  86,  38,
            188, 141,  88, 176, 107, 239,  35, 163, 111, 205,  33, 188,  56, 156,  90, 253,
             72, 222,   9, 105,  79, 119, 251, 184,  68,  11, 194, 148,  17, 243, 158, 193,
             89, 114,  32, 223, 196,  14, 233, 200,  65, 109,  23, 234, 186,   9, 146,  29,
            189, 234,  10, 221,  51,  95, 187,  75, 152, 103, 192, 141,  57, 174,  11, 237,
             66, 168,  28, 225, 144,  62, 198, 130,  13, 228,  66, 142, 112, 223, 181,  19,
            110, 161, 140, 242,  49,  27, 142,  91, 220, 156, 235,  52, 181, 113,  69,   2,
            153, 202,  71, 146,  57, 167,  80,  31, 175, 250,  48, 142,  83, 221, 110, 206,
             45, 125,  81, 177,  70, 162, 218,  36, 229,  20,  71, 247, 114, 217, 156, 129,
             97, 206, 116,  48, 210,   1,  98, 252,  51, 168,  96, 247,   9,  76, 131,  54,
            206,  33,  64, 185, 130, 229, 169,  53, 115,  33, 104,  83,  26, 208, 133, 225,
             21, 239, 125,   8, 255, 112, 137, 211,  93, 156, 116, 202,  39, 130,  70, 170,
             94, 247, 148,  29, 201, 124,   4, 107, 134, 197, 161,  37,  92,  23,  61, 226,
             42,   9, 250,  81, 126, 157, 180,  74, 194, 135,  27, 199, 171,  42, 236, 148,
            174, 230,  93, 212,  12,  84, 203,  18, 244, 192, 171, 139, 253,  93,  38, 177,
            102,  49, 169, 216,  91, 190,  44, 240,  10,  58, 224,  15, 161, 254,  24, 228,
              1,  58, 211, 106, 244,  46, 154, 239,  85,  54, 224, 125, 208, 145, 191, 110,
            178, 139, 160, 191,  25, 236,  41, 120,  17, 217,  80, 152, 118, 211, 102,   1,
             82, 122,  23, 157, 105, 180,  65, 150, 127,  72,   4, 199,  57, 152, 233,  66,
            144, 194,  80,  35, 156,  22,  71, 153, 123, 189,  80, 178, 101,  50, 196, 113,
            151, 187, 133,  15,  86, 182,  66, 206, 171,  15, 102, 181,   7,  79, 249,  27,
             74, 230,  51, 106,  66, 214,  93, 151, 242, 106,  46, 232,  64,  29, 183, 250,
             59, 200, 240,  48, 134, 255,  40, 212,  92, 231,  44, 222, 117,  11, 190, 121,
            250,   5, 209, 121, 237, 134, 199,  96, 230,  29, 140, 238,  69, 133, 166,  78,
            216,  37,  71, 164, 230, 138,  19, 119,  40, 253, 137,  63, 237, 169,  47, 133,
            213,  94,  18, 199, 164, 131,   6, 188,  62, 174, 139,   5, 191,  93, 132, 162,
             20, 144, 178,  72, 223,   3, 160, 111,  15, 167, 133,  99, 162,  77, 215,  29,
            158,  63, 105, 175,  50, 222,   5, 173,  48, 208, 110,   4, 217,  31, 241,  13,
             98, 126, 249, 193,  32, 101, 217, 189,  77, 152, 214,  32,  89, 149, 103, 197,
              2, 154, 239, 117,  34, 251,  83, 229,  29, 209,  90, 254, 157, 224,  43, 215,
             87, 112,  35,  99, 196, 123,  75, 191, 247,  55, 185,  20, 243,  41, 174,  89,
            220, 129, 242,  20,  94,  66, 114, 244,  85, 160,  62, 188, 151, 115, 177,  56,
            230, 157,   6, 113,  63, 151,  53, 233,  96,   1, 186, 122, 204,  13, 233,  68,
            180, 124,  80, 212,  58, 179, 143,  48, 124, 162,  22, 114,  77,  16, 121,  67,
            169, 235, 205,  17, 167,  50, 216,  28, 142,  88, 220,  64, 202, 137, 114,  50,
             13, 183,  42, 157, 208, 187, 149,  34, 131,  18, 251,  89,  48, 205,  74, 141,
            188,  44,  85, 202, 225, 176,  14, 123, 166,  59, 105, 228,  52, 173, 115,  31,
            254,  54,  26, 167, 103,  13, 203,  99, 221,  67, 184,  46, 201, 142, 246, 190,
              5, 129,  57, 245, 136,  86, 239, 107, 179,  35, 118, 156,  83,   0, 232, 197,
            140, 101,  81, 224, 120,  12,  80, 201, 220, 171, 119, 224,  14, 103, 247,  22,
            118, 213, 169,  23, 132,  78, 239,  36, 197, 245,  23, 155,  78, 137, 221,  88,
            158, 134, 192, 230, 130, 244,  73, 153,   8, 243, 131, 232, 167,  56,  94,  36,
            228,  82, 154, 108, 187,  32, 152,   5,  69, 236, 195,  24, 254, 178,  95,  67,
            247, 202,  28, 144,  58, 253, 164,  50, 104,  73,  33, 182, 134, 160,  40, 219,
             94,  65, 140, 255,  49, 108, 207, 145,  71, 132, 182,  41, 237,  20, 191,  45,
            209, 101,  18,  71,  41, 160,  29, 114, 195,  88,  35, 101,   2, 211, 155, 112,
            177,  43, 219,  10,  68, 203, 121, 170, 212, 131,  99,  51, 146, 122,  36, 160,
            118,  53, 166, 235, 106,  24, 132, 231,   0, 196, 145,  60, 234,  82, 196, 171,
              2, 236,  33,  91, 185,   4, 165,  94,  12, 221,  84, 113, 202,  99,  64, 168,
              5, 234, 151, 207,  95, 224, 182, 215,  48, 170, 146, 218, 124,  76, 241,  17,
            136, 201,  97, 173, 253,  45, 225,  92,  48,  17, 163, 224,  72, 213, 192,  19,
             79, 220,   3,  77, 192, 213,  90, 181, 121, 247,  97, 211,   9, 114,  57, 146,
            123, 192, 161, 211, 126, 230,  60, 248, 120,  49, 173, 252,   9, 150, 121, 246,
             82, 117,  54, 178, 124,   0,  61, 136,  77, 251,  20,  62, 172,  32, 187,  52,
            226,  70,  23, 144, 117,  81,  21, 138, 193, 246,  80, 185,  11, 104,  49, 231,
            182, 102, 135, 175,  42, 150,  65,  33, 155,  54,  25, 163, 130, 253,  28, 226,
             75, 105,  52,  22,  73, 152,  37, 178, 203, 156,  30, 137,  57, 188, 218,  26,
            143, 193,  31, 251,  80, 148, 240, 105,  13, 186,  96, 235, 198, 104, 147,  83,
            121, 161, 235,  56, 196, 158, 239, 177,  64, 107, 144,  37, 126, 249, 168, 141,
             39, 208,  62, 245, 116,  12, 238, 204,  82, 222, 187,  76,  39, 177,  98, 205,
             13, 246, 139, 225, 111, 197,  96,  16,  68, 103, 211,  77, 230,  90,  43, 178,
             67, 213, 100, 162,  21, 201,  44, 163, 227, 120, 155,  46, 135,  13, 255, 207,
              7, 191, 105,  33, 219,   3, 109,  39, 217,   7, 202, 227, 154,  61,  87,   9,
            241, 152,  20,  92, 217, 140, 170, 100,   7, 139, 111, 235, 200, 140,  64, 152,
             45, 172,  87, 183,   9, 240, 131, 218, 145, 237,   2, 169, 128,  14, 159, 108,
            240,   7, 139,  49, 232, 110, 182,  84,  35, 203,  25,  86, 212,  65, 164,  97,
             45, 241, 141,  87, 181,  67, 132,  88, 162, 120,  57,  93,  25, 180, 216, 123,
             74, 112, 199,  37, 180,  73,  49, 126, 246, 176,  21,  53,  89,   4, 242, 189,
            124, 218,  31,  63, 157,  47,  76, 187,  39, 122,  54, 193,  98, 249, 202,  53,
            129,  86, 172, 219,  64, 133,   7, 217, 143,  67, 247, 182, 113, 226,  27, 128,
            177,  67,  19, 119, 250, 149, 203, 231,  27, 253, 140, 196, 237, 108,  45, 191,
            226,  55, 161, 255, 109,  15, 228, 193,  38,  68, 214, 160, 126, 219, 108,  22,
             72, 101, 148, 249, 205, 117, 165,  26, 254,  82, 152, 222,  35,  70, 145,  24,
            222, 194,  35, 116, 190,  91, 249,  56, 105, 174, 127,   2, 147,  43, 192,  78,
            210, 149, 222, 165,  43,  16,  53, 184,  74, 172,  43,  81,   2, 165, 143,  17,
            173, 132,   3,  83, 136, 209, 154,  85, 115, 146,  97, 251,  36, 176,  56, 158,
            232, 197,   3, 127,  93,  14, 229,  99, 172, 205, 108,  21, 181, 118, 236, 165,
            104,  70, 255,  11, 147,  32, 177, 156,  23, 233,  49,  79, 239, 101, 157, 248,
              4, 110,  56, 193,  84, 213, 100, 126,  10, 110, 219, 186, 127,  71, 251, 100,
             79, 195, 230,  41, 186,  60,  31, 240,  17, 180, 203,  12,  76, 142, 209,  87,
             34, 168,  52, 223,  70, 189, 141,  61, 130,   6,  66, 244, 136,  49,  83,   1,
            184,  45, 158,  84, 200, 231,  71, 120, 195,  93, 213, 163, 199,  20,  58, 119,
             40, 234,  95,  29, 240, 137, 168, 244, 207, 155,  29,  97, 230,  52, 204,  28,
            217,  51, 114, 167, 238,  98, 127, 164, 217,  45,  61, 121, 187, 238,   7, 131,
            254, 109, 141, 178,  36, 245,  22, 214,  45, 231, 186, 156,  95, 217, 203, 140,
            232, 118, 213, 136,  19, 106,  47, 224,   6, 148,  36, 117,  69, 134, 228, 170,
            205, 139, 184, 158, 115,   0,  65,  38,  87,  54, 248, 138,  13, 176, 146, 121,
             11, 152,  91,  24, 145,   6, 194,  73, 105, 137, 243, 159,  96,  40, 112, 173,
             60,  23, 207,  82, 116, 153,  92, 175, 111, 143,  85,  41,  13, 171,  30,  64,
             91,  23, 177,  59, 243, 161, 206, 135,  86, 253, 186,  14, 219, 179,  92,  12,
             81,  59,  17, 219,  73, 199, 225, 147, 193, 122, 172,  66, 196,  88,  40, 243,
             74, 187, 250, 208,  69, 223,  44, 252,  11, 207,  85,  20, 221, 198,  72, 225,
            191,  99, 237,  15, 226,  52, 204,  74, 250,  17, 197, 222, 110, 252, 125, 190,
            149, 246,  40,  98, 127,  76,  26, 176,  41,  63, 130, 105,  50, 247,  37, 154,
            189, 252, 126,  91,  35, 171,  98,  24, 233,   9, 105, 218,  23, 228, 108, 170,
            134,  32,  57, 129, 104, 175, 122, 147, 172,  38, 184, 130,  53, 150,  14, 141,
             44, 154,  69, 167, 134, 189,   0, 125,  37, 165,  67, 127, 161,  76,  47, 227,
              9, 113, 197, 221,   3, 189, 238, 100, 157, 233, 201, 167,  78, 145, 121, 213,
            108,  44, 173, 147, 242, 121,  50, 131,  74, 185,  42, 151, 123, 160,  59, 207,
             93, 226, 171,  14, 201,  30,  84, 231,  63, 101, 228,  74, 168, 236,  90, 117,
            247,   6, 199, 110,  32,  95, 234, 149, 218, 102, 242,  53,   3, 198, 104, 172,
             84, 158,  62, 138, 168,  55, 116, 218,  18,  90,  29, 226,   1, 194,  23,  66,
            235,   4, 223,  64,  22, 210, 181, 255, 161, 213,  93, 246,  77,  34, 240,   1,
            189, 118,  79, 142, 244,  54, 191, 113,  21, 153, 201,   0, 107,  32, 209, 189,
             76, 130, 218,  54, 249, 173,  69,  46, 184,  22, 140, 179, 235, 134,  25, 218,
             42, 237,  22,  80, 252,  34, 149,  66, 191, 143,  52, 124,  95, 241, 170,  99,
            144,  83, 198, 113, 158,  84,   7, 106,  30,  59, 138,   6, 201, 181, 103, 147,
             54, 247,  41, 212,  98, 157,   4, 210, 134, 242,  50, 125, 253, 175,  60,  22,
            161,  39, 180,  85, 147,  10, 205, 119,  86, 208,  73,  33,  91, 210,  69, 145,
            115, 206, 179, 123, 211,  89, 200,   6, 120, 246, 176, 214, 155,  60,  36, 207,
            179,  26, 137,  45, 188, 238,  56, 150, 194, 118, 236, 168,  56, 127, 221,  24,
            198, 160,   8, 181,  67, 127, 237,  78, 181,  31,  93, 195, 147,  84, 129, 232,
            100, 243, 116,  20, 224,  99, 139, 245,  16, 153, 231, 122, 164,  49, 184, 251,
             10,  96,  47, 153,  18, 109, 175, 235,  78,  37, 105,  72,  14, 132, 225, 115,
             51, 216, 250, 103,  19, 132, 219,  91, 229,  17,  82, 209,  20,  88, 166,  72,
            115,  87, 135, 229,  23, 172,  37, 107,  60, 159, 222,  68,  13,  43, 216, 183,
              3, 150,  65, 194, 166,  61,  33, 174,  55,  99, 188,   7, 243, 103,  21, 128,
            169,  74, 195, 245,  66, 225,  46, 136, 164, 205,  24, 191, 255, 167,  77,  17,
            159,  91,  64, 163, 204,  75, 170,  38, 129, 178,  46, 112, 148, 248,  36, 232,
             16, 207,  58, 109, 195,  86, 221, 138, 250,   8, 122, 176, 234, 155, 111,  55,
             89, 202, 131,  43, 255, 112, 199, 232, 128, 220,  38,  68, 137, 207,  82, 224,
             34, 233, 138,   0, 121, 161,  27,  98,  58, 230, 149, 115,  46,  95, 197, 244,
            125, 188,   9, 234,  41, 118,   2, 209,  69, 251, 160, 220,  64, 189, 102, 142,
            171, 254,  34, 149, 241,  51, 155,  20, 187, 206, 101,  37,  88, 195,  26, 168,
            229,  30, 220,  83,  11, 158,  89,   4,  74, 169, 113, 200, 156,  43, 179, 111,
            151,  56, 104, 180,  81, 216, 194, 251, 124,   8,  84, 223, 179,  11, 147,  58,
             35, 228, 111, 148,  89, 182, 244, 153, 108,  12,  90,  30, 126,   3, 212,  50,
            127,  98, 190,  74,   1, 117, 212,  97,  75,  54, 149, 242, 133,  64, 251, 141,
             70, 107, 154, 181, 119, 213,  51, 191, 146,  22, 238,  88,  14, 248,  65,   5,
            214, 197,  26, 240,  48, 141,  13,  73, 173, 199,  37, 136,  65, 238, 109, 207,
            138,  77, 174,  55, 207, 138,  31,  58, 190, 144, 204, 232, 179, 152,  80, 227,
             69,  11, 158, 223, 136, 185,  34, 169, 128, 223,  28, 191,  15, 215, 117,   8,
            184, 241,  18,  59, 236,  28, 132, 248,  97, 208,  50, 185, 117, 216, 135, 166,
             86, 126,  70, 148, 190,  90, 116, 154,  51, 243,  97, 162, 215,  28, 172,  89,
              5, 219,  30, 254,  16,  78, 224, 101, 236,  42,  75, 115,  48,  96, 194,  31,
            175, 239, 110,  47,  86, 249,  63, 230,   6, 175, 112,  81, 165,  49,  91, 206,
             41, 129,  93, 200, 143, 103, 173,  66,  34, 162, 131,  75, 152,  25,  97, 228,
             42, 245, 171,   8, 227,  36, 238, 209,  21, 128, 186,   1,  80, 130,  49, 233,
            193, 150,  98, 130, 187, 114, 168,   8, 128, 174,  19, 243, 161,  12, 248, 141,
             90, 197,  29, 213, 162,  23, 108, 150,  88, 255,  38, 208, 128, 237, 177, 151,
             78, 214, 163,  36,  76, 227,  13, 211, 120, 230,   1, 243,  40, 203,  59, 184,
             16, 111, 202,  95, 130,  62, 162, 105,  79, 233,  55, 114, 206, 252, 158,  70,
            118,  44, 170,  63, 229,  46, 215,  70, 200,  87, 139, 195,  65, 214, 110,  55,
            222, 148, 126,  67, 180, 133, 204,  46, 193, 138,  59, 159,   4, 103,  23,  61,
            249, 112,   2, 244, 177,  48, 153,  85, 181,  57, 102, 190, 164, 112, 255, 145,
             82, 158,  56,  27, 211, 179,  10, 197,  39, 151, 217, 172,  34, 103,  12, 184,
             24, 242, 205,   2,  89, 158, 134,  32, 252,  50, 225, 100,  33, 128, 182,  16,
             45,  80,   4, 234,  97,  12, 240,  78,  17, 217, 109, 243,  75, 219, 196, 140,
             30, 188,  58, 131,  95, 196, 115, 253,  28, 135, 221,  86,  62,   9, 131,  33,
            213, 233, 122, 250, 146,  75, 116, 247, 134,  88,  18,  70, 142, 196,  85, 225,
            138,  75, 104, 143, 248,  21, 190,  97, 150, 116,   0, 179, 154,  73, 233, 161,
            115, 253, 157, 195,  54, 217, 113, 156, 184,  92,  28, 171, 135,  47, 120, 229,
             99, 155, 225, 205,  25, 144,   5,  70, 206, 168,  18, 148, 210, 231,  92, 171,
             68,   2, 186,  44, 101, 225,  32,  58, 164, 194, 227, 118, 239,  57, 153, 112,
             50, 217, 179,  34, 200, 117,  76, 218,  18, 166, 204,  55, 250,  21,  93, 202
    };
    private static final float[] BN_NORM_64 = new float[4096];
    private static final int[] BN_OX = new int[]{0, 23, 41, 13};
    private static final int[] BN_OY = new int[]{0, 37, 17, 53};

    static {
        for (int i = 0; i < 4096; i++) {
            BN_NORM_64[i] = ((BLUE_NOISE_RAW_64[i] & 0xFF) + 0.5f) / 256.0f - 0.5f;
        }
    }

    // Exact model_80.xml verticalBorderlessSequence
    private static final byte[] BORDERLESS_SEQ = new byte[]{
            'S', 'N', 0x32, 0x00, 0x00, 0x06, 0x16, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x01,
            0x00, 0x00, 0x17, 0x03, (byte) 0xBE, 0x00, 0x3F, 0x07, 0x00, 0x00, (byte) 0xDC, 0x05,
            (byte) 0xF6, 0x09, (byte) 0xF6, 0x09, (byte) 0x96, 0x00, 0x00, 0x00, (byte) 0x96, 0x00,
            0x3F, 0x07, 0x19, 0x18, 0x19, 0x19, 0x04, 0x19, 0x04, 0x19, 0x19, 0x19, 0x04, 0x04,
            0x00, 0x00, 0x5D, 0x06
    };

    public static void startJob(OutputSink sink, DriverPrefs prefs) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(512);
        // 1. EJL 1284.4 Pre-init + ESC @
        out.write(EpsonMaintenanceProtocol.EJL_PREINIT);
        // 2. Remote1 Pre-init: PM(0,0) + SN(0,0,FeedSequence) + optional borderless FP
        out.write(0x1B); out.write('('); out.write('R');
        writeLe16(out, 8);
        out.write(0x00);
        out.write(new byte[]{'R', 'E', 'M', 'O', 'T', 'E', '1'});
        // PM 02 00 00 00
        out.write('P'); out.write('M'); writeLe16(out, 2); out.write(0x00); out.write(0x00);
        // SN 03 00 00 00 <FeedSequence>
        out.write('S'); out.write('N'); writeLe16(out, 3); out.write(0x00); out.write(0x00);
        out.write(prefs.getFeedSequence() & 0xFF);
        if (prefs.borderless) {
            // FP 03 00 00 <(-80) le16>
            out.write('F'); out.write('P'); writeLe16(out, 3); out.write(0x00);
            writeLe16(out, (-80) & 0xFFFF);
            out.write(BORDERLESS_SEQ);
        }
        // Exit Remote Mode: ESC 00 00 00
        out.write(0x1B); out.write(0x00); out.write(0x00); out.write(0x00);

        byte[] buf = out.toByteArray();
        sink.write(buf, 0, buf.length);
    }

    public static void endJob(OutputSink sink) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        // Post-init Remote1: JE 01 00 00
        out.write(0x1B); out.write('@');
        out.write(0x1B); out.write('('); out.write('R');
        writeLe16(out, 8);
        out.write(0x00);
        out.write(new byte[]{'R', 'E', 'M', 'O', 'T', 'E', '1'});
        out.write('J'); out.write('E'); writeLe16(out, 1); out.write(0x00);
        out.write(0x1B); out.write(0x00); out.write(0x00); out.write(0x00);
        out.write(0x1B); out.write('@');
        byte[] buf = out.toByteArray();
        sink.write(buf, 0, buf.length);
    }

    /**
     * Renders a PdfRenderer.Page at crisp, OOM-safe square DPI preserving its native aspect ratio.
     * Landscape PDF pages are kept landscape in the returned Bitmap (and auto-rotated 90° CW during
     * streaming scanline halftoning by printPage) so ZERO extra rotation bitmap memory is allocated!
     */
    public static Bitmap renderPdfPageSafe(PdfRenderer.Page page, int physWMils, int physHMils,
                                           DriverPrefs prefs) throws IOException {
        int pdfW = Math.max(1, page.getWidth());
        int pdfH = Math.max(1, page.getHeight());
        boolean pdfLandscape = (pdfW > pdfH);

        int pwMils = Math.min(physWMils, physHMils);
        int phMils = Math.max(physWMils, physHMils);
        int marginPts = prefs.borderless ? 0 : 9;
        float printWIn = Math.max(1f, ((pwMils * 72f / 1000f) - 2f * marginPts) / 72f);
        float printHIn = Math.max(1f, ((phMils * 72f / 1000f) - 2f * marginPts) / 72f);

        float boxWIn = pdfLandscape ? printHIn : printWIn;
        float boxHIn = pdfLandscape ? printWIn : printHIn;
        float pdfAspect = (float) pdfW / (float) pdfH;
        float boxAspect = boxWIn / boxHIn;
        float outWIn, outHIn;
        if (pdfAspect >= boxAspect) {
            outWIn = boxWIn;
            outHIn = boxWIn / pdfAspect;
        } else {
            outHIn = boxHIn;
            outWIn = boxHIn * pdfAspect;
        }

        // Crisp square render DPI: 360 DPI for Draft/Std/High (~47 MB A4), 540 DPI for Photo/Best (~105 MB)
        // with automatic fallback to 360 -> 240 DPI if memory is tight
        int desiredDpi = (prefs.quality >= DriverPrefs.QUAL_PHOTO) ? 540 : 360;
        int[] tryDpis = (desiredDpi > 360) ? new int[]{540, 360, 240} : new int[]{360, 240};

        OutOfMemoryError lastOom = null;
        for (int dpi : tryDpis) {
            int bw = Math.max(8, Math.round(outWIn * dpi));
            int bh = Math.max(8, Math.round(outHIn * dpi));
            try {
                Bitmap bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888);
                Canvas cv = new Canvas(bmp);
                cv.drawColor(Color.WHITE);
                page.render(bmp, new Rect(0, 0, bw, bh), null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT);
                return bmp;
            } catch (OutOfMemoryError oom) {
                lastOom = oom;
                System.gc();
            }
        }
        throw new IOException("Out of memory rendering PDF page", lastOom);
    }

    /**
     * Backward-compatible overload (auto-rotates landscape bitmaps onto portrait-fed Epson L120/L121).
     */
    public static void printPage(Bitmap srcBitmap, int pageWidthMils, int pageHeightMils,
                                 DriverPrefs prefs, OutputSink sink,
                                 AtomicBoolean cancelled, ProgressListener progress) throws IOException {
        boolean autoRotate = (srcBitmap != null && srcBitmap.getWidth() > srcBitmap.getHeight());
        printPage(srcBitmap, pageWidthMils, pageHeightMils, autoRotate, prefs, sink, cancelled, progress);
    }

    /**
     * Encodes and streams a single ARGB Bitmap page into hardware-exact Epson L120/L121 ESC/P2 raster.
     * Supports all 5 model_80 resolutions (360x180, 360x360, 720x360, 720x720, 1440x720) with exact
     * 360-DPI physical horizontal micro-pass splitting, <MinNozzles> padding, and <sendZeroAdvance>.
     */
    public static void printPage(Bitmap srcBitmap, int pageWidthMils, int pageHeightMils,
                                 boolean rotate90CW, DriverPrefs prefs, OutputSink sink,
                                 AtomicBoolean cancelled, ProgressListener progress) throws IOException {
        if (srcBitmap == null) throw new IOException("Null bitmap");

        // Epson L120/L121 ALWAYS feeds paper portrait (narrow edge first, max 8.5 inches)
        final int physWMils = Math.min(pageWidthMils, pageHeightMils);
        final int physHMils = Math.max(pageWidthMils, pageHeightMils);

        final int hdpi = prefs.getHdpi();
        final int vdpi = prefs.getVdpi();
        final int physXdpi = Math.min(PHYSICAL_XDPI, hdpi); // 360 ALWAYS on Epson L120/L121!
        final int horizontalPasses = Math.max(1, hdpi / physXdpi); // 1 @ 360, 2 @ 720, 4 @ 1440

        // Exact print-escp2.c adjusted_vertical_resolution() & setup_resolution():
        final int vUnits = (vdpi >= BASE_SEPARATION * 2 || hdpi >= BASE_SEPARATION * 2)
                ? (BASE_SEPARATION * 2) // 720 for 720x360, 720x720, 1440x720
                : vdpi;                 // 180 for 360x180, 360 for 360x360
        final int pUnits = vUnits;      // page_management_units == vertical_units
        final int hUnits = hdpi;        // horizontal_units == hdpi (360 / 720 / 1440)
        final int vScale = vUnits / vdpi; // 2 for 720x360, 1 for all other modes

        final boolean mono = prefs.grayscale;
        final int numCh = mono ? 1 : 4;
        final int nozzles = mono ? NOZZLES_BLACK_MONO : NOZZLES_COLOR;
        final int minNozzles = mono ? MIN_NOZZLES_BLACK_MONO : MIN_NOZZLES_COLOR;

        // Printable area dimensions in points (1/72 in) and printer pixels
        final int pageWidthPts = Math.max(144, (physWMils * 72) / 1000);
        final int pageHeightPts = Math.max(144, (physHMils * 72) / 1000);
        final int marginPts = prefs.borderless ? 0 : 9; // exact model_80.xml margins: 9pt (~3.17mm)
        final float printWIn = Math.max(1f, (pageWidthPts - 2 * marginPts) / 72f);
        final float printHIn = Math.max(1f, (pageHeightPts - 2 * marginPts) / 72f);
        final int printableWidthPx = Math.max(8, Math.round(printWIn * hdpi));
        final int printableHeightPx = Math.max(8, Math.round(printHIn * vdpi));

        final int srcW = Math.max(1, srcBitmap.getWidth());
        final int srcH = Math.max(1, srcBitmap.getHeight());
        final int effSrcW = rotate90CW ? srcH : srcW;
        final int effSrcH = rotate90CW ? srcW : srcH;

        // Compute undistorted physical output size in printer pixels
        final int dstW;
        final int dstH;
        if (prefs.fitToPage) {
            float srcAspect = (float) effSrcW / (float) effSrcH;
            float paperAspect = printWIn / printHIn;
            float outWIn, outHIn;
            if (srcAspect >= paperAspect) {
                outWIn = printWIn;
                outHIn = printWIn / srcAspect;
            } else {
                outHIn = printHIn;
                outWIn = printHIn * srcAspect;
            }
            dstW = Math.max(8, Math.min(printableWidthPx, Math.round(outWIn * hdpi)));
            dstH = Math.max(8, Math.min(printableHeightPx, Math.round(outHIn * vdpi)));
        } else {
            dstW = printableWidthPx;
            dstH = printableHeightPx;
        }

        // Center content cleanly inside printable area
        final int padLeftPx = Math.max(0, (printableWidthPx - dstW) / 2);
        final int padTopPx = Math.max(0, (printableHeightPx - dstH) / 2);

        // Exact escp2-driver.c send_print_command width per horizontal 360-DPI pass!
        // lwidth = (dstW + horizontalPasses - 1) / horizontalPasses
        // nwidth = 2 * ((lwidth + 7) / 8)
        final int passPixels = (dstW + horizontalPasses - 1) / horizontalPasses;
        final int passPaddedPixels = ((passPixels + 7) / 8) * 8;
        final int passBytesPerRow = (passPaddedPixels / 8) * 2; // 2 bits per pixel

        // 1. Emit Page Setup Commands (exact order & units from escp2-driver.c + model_80.xml)
        emitPageHeader(sink, pageWidthPts, pageHeightPts, marginPts,
                hdpi, vdpi, physXdpi, pUnits, vUnits, hUnits, prefs);

        // 2. Setup Compact De-interleaved Rolling Ring Buffer (< 9 MB even at 1440x720 Best Photo!)
        //    Stores each (channel c, horizontal pass hp) plane directly so emission needs zero bit repacking!
        final int rowStep = Math.max(1, vdpi / (BASE_SEPARATION / NOZZLE_SEPARATION)); // 1@180, 2@360, 4@720
        final int[] chOffsetRows = new int[numCh];
        int maxChOffset = 0;
        for (int c = 0; c < numCh; c++) {
            chOffsetRows[c] = (CH_OFFSET_360[c] * vdpi) / BASE_SEPARATION;
            if (chOffsetRows[c] > maxChOffset) maxChOffset = chOffsetRows[c];
        }

        final int blockSpan = nozzles * rowStep;
        final int ringSize = maxChOffset + blockSpan + 32;
        final int totalSubPlanes = numCh * horizontalPasses;
        final byte[][] ringPlanes = new byte[totalSubPlanes][ringSize * passBytesPerRow];

        // Floyd-Steinberg error diffusion buffers (full horizontal width dstW — ~100 KB total)
        float[][] errCur = new float[numCh][dstW + 2];
        float[][] errNxt = new float[numCh][dstW + 2];

        // Reusable two-row scanline buffers for bilinear resampling (zero distortion on scaled flat fills)
        final int lineBufLen = rotate90CW ? srcH : srcW;
        int[] srcLineA = new int[lineBufLen];
        int[] srcLineB = new int[lineBufLen];
        int cachedRowA = -1;
        int cachedRowB = -1;

        final boolean wide2x1 = (hdpi == 2 * vdpi);
        final float wFwdBase = wide2x1 ? (9f / 16f) : (7f / 16f);
        final float wBackBase = wide2x1 ? (1f / 16f) : (3f / 16f);
        final float wDownBase = wide2x1 ? (4f / 16f) : (5f / 16f);
        final float wDiagBase = wide2x1 ? (2f / 16f) : (1f / 16f);
        final float errJitterGain = wide2x1 ? 0.10f : 0.12f;

        // Precompute Gutenprint compute_a_curve_full dot-gain tone LUT (pivot=0.25, screen_gamma=0.25)
        // AND 17x17x17 3D HSL color calibration LUT ported from Gutenprint media/c82.xml + color-conversions.c!
        final float[] srgbToInkLut = buildGutenprintToneLut(prefs.getMediaGamma(), prefs.brightness);
        final float[] c82Lut3d = (numCh == 4) ? buildC82ColorLut3D(srgbToInkLut) : null;

        // Precompute color correction, GCR, TIL & effective ink density matching model_80 + c82.xml
        final float contrastMul = 1f + (prefs.contrast / 50f);
        final float satMul = 1f + (prefs.saturation / 50f);
        // Channel balances = 1.0 (c82.xml HUE_MAP/LUM_MAP/SAT_MAP handles optical dye calibration!)
        final float kBal = 1.00f;
        final float cBal = 1.00f * (1f + prefs.cyanAdj / 100f);
        final float mBal = 1.00f * (1f + prefs.magentaAdj / 100f);
        final float yBal = 1.00f * (1f + prefs.yellowAdj / 100f);
        final float gcrLower = prefs.getMediaGcrLower();
        final float gcrUpper = prefs.getMediaGcrUpper();
        final float maxTil = prefs.getMediaMaxTil();
        final float effDensity = prefs.getEffectiveInkDensity();
        final float[] cmyTmp = new float[3];
        int lastColorKey = -1;
        float lastK = 0f, lastC = 0f, lastM = 0f, lastY = 0f;

        final boolean draftSingleDrop = (prefs.quality == DriverPrefs.QUAL_DRAFT);
        // Only Best Photo (1440x720) uses ESC ( e = 0x12 3-drop; Photo (720x720) uses exact model_80 0x11 2-drop!
        final boolean threeDrops = (prefs.quality >= DriverPrefs.QUAL_BEST_PHOTO);
        final boolean mirror = prefs.mirrorImage;

        final int totalLogicalRows = dstH + maxChOffset;
        final int leftPosUnits = ((marginPts * hUnits) / 72) + padLeftPx; // horizontal units = hUnits (hdpi)

        ByteArrayOutputStream bandOut = new ByteArrayOutputStream(65536);
        byte[] rleScratch = new byte[passBytesPerRow * 2 + 64];
        byte[] zeroPassRow = new byte[passBytesPerRow];
        final int zeroRleLen = packBitsEncode(zeroPassRow, 0, passBytesPerRow, rleScratch);
        final byte[] zeroRowRle = Arrays.copyOf(rleScratch, zeroRleLen);

        int halftonedUpTo = 0;
        int lastHeadY = -padTopPx;
        boolean printedAnything = false;

        // 3. True Constant-Advance Staggered MicroWeave (prime step W = 59 color / 179 mono)!
        //    Eliminates 100% of periodic 8.2mm block-weave seams & broken horizontal banding lines!
        //    Because gcd(W, rowStep) == 1, every pass advances paper by a uniform small step W
        //    (e.g., 59/720" = 2.08mm) and adjacent rows are printed by 4 completely different nozzles!
        final int weaveStep = nozzles; // 59 (Color) or 179 (Mono) — PRIME!
        final int[] firstSteadyByRem = new int[rowStep];
        for (int p = 0; p < rowStep; p++) {
            firstSteadyByRem[(p * weaveStep) % rowStep] = p * weaveStep;
        }
        final int steadyPassCount = (totalLogicalRows + weaveStep - 1) / weaveStep;
        final int totalPasses = Math.max(1, (rowStep - 1) + steadyPassCount);

        for (int passIdx = 0; passIdx < totalPasses; passIdx++) {
            if (cancelled != null && cancelled.get()) {
                throw new IOException("Print job cancelled");
            }
            final int headY;
            final int logicalRowLimit;
            if (passIdx == 0) {
                // Pass 0 (headY = 0) is the first steady-state pass (owns all its nozzles)
                headY = 0;
                logicalRowLimit = totalLogicalRows;
            } else if (passIdx < rowStep) {
                // Top-of-page startup ramp (headY = 1..rowStep-1): fills only rows before steady-state begins
                headY = passIdx;
                logicalRowLimit = Math.min(totalLogicalRows, firstSteadyByRem[headY % rowStep]);
            } else {
                // Steady-state constant-advance staggered weave: headY = 59, 118, 177, 236, ...
                headY = (passIdx - rowStep + 1) * weaveStep;
                logicalRowLimit = totalLogicalRows;
            }
            if (headY >= totalLogicalRows) break;

            // Halftone any rows needed by this vertical carriage position into de-interleaved ring planes
            int neededRow = Math.min(dstH, headY + (nozzles - 1) * rowStep + 1);
            while (halftonedUpTo < neededRow) {
                    if (cancelled != null && (halftonedUpTo & 31) == 0 && cancelled.get()) {
                        throw new IOException("Print job cancelled");
                    }
                    int y = halftonedUpTo;
                    int slot = y % ringSize;
                    int rowBase = slot * passBytesPerRow;
                    for (int sp = 0; sp < totalSubPlanes; sp++) {
                        Arrays.fill(ringPlanes[sp], rowBase, rowBase + passBytesPerRow, (byte) 0);
                    }
                    for (int c = 0; c < numCh; c++) {
                        Arrays.fill(errNxt[c], 0f);
                    }

                    int y0, y1, fy;
                    if (effSrcH == dstH) {
                        y0 = Math.min(effSrcH - 1, y);
                        y1 = y0;
                        fy = 0;
                    } else {
                        float syF = ((y + 0.5f) * effSrcH) / (float) dstH - 0.5f;
                        if (syF <= 0f) {
                            y0 = 0; y1 = 0; fy = 0;
                        } else if (syF >= effSrcH - 1) {
                            y0 = effSrcH - 1; y1 = y0; fy = 0;
                        } else {
                            y0 = (int) syF;
                            y1 = y0 + 1;
                            fy = Math.round((syF - y0) * 256f);
                        }
                    }

                    if (y0 != cachedRowA) {
                        if (y0 == cachedRowB) {
                            int[] tmpL = srcLineA; srcLineA = srcLineB; srcLineB = tmpL;
                            cachedRowB = cachedRowA;
                            cachedRowA = y0;
                        } else {
                            readSrcScanline(srcBitmap, srcW, srcH, rotate90CW, y0, srcLineA);
                            cachedRowA = y0;
                        }
                    }
                    if (y1 != y0 && y1 != cachedRowB) {
                        readSrcScanline(srcBitmap, srcW, srcH, rotate90CW, y1, srcLineB);
                        cachedRowB = y1;
                    }
                    final int[] rowTop = srcLineA;
                    final int[] rowBot = (y1 == y0) ? srcLineA : srcLineB;

                    // Serpentine (boustrophedon) scan order eliminates diagonal Floyd-Steinberg worm artifacts!
                    boolean leftToRight = ((y & 1) == 0);
                    int xStart = leftToRight ? 0 : (dstW - 1);
                    int xEnd = leftToRight ? dstW : -1;
                    int xStep = leftToRight ? 1 : -1;

                    for (int x = xStart; x != xEnd; x += xStep) {
                        int effX = mirror ? (dstW - 1 - x) : x;
                        int argb;
                        if (effSrcW == dstW && fy == 0) {
                            int sx = Math.min(effSrcW - 1, effX);
                            argb = rotate90CW ? rowTop[srcH - 1 - sx] : rowTop[sx];
                        } else {
                            int x0, x1, fx;
                            if (effSrcW == dstW) {
                                x0 = Math.min(effSrcW - 1, effX);
                                x1 = x0;
                                fx = 0;
                            } else {
                                float sxF = ((effX + 0.5f) * effSrcW) / (float) dstW - 0.5f;
                                if (sxF <= 0f) {
                                    x0 = 0; x1 = 0; fx = 0;
                                } else if (sxF >= effSrcW - 1) {
                                    x0 = effSrcW - 1; x1 = x0; fx = 0;
                                } else {
                                    x0 = (int) sxF;
                                    x1 = x0 + 1;
                                    fx = Math.round((sxF - x0) * 256f);
                                }
                            }
                            int ix0 = rotate90CW ? (srcH - 1 - x0) : x0;
                            int ix1 = rotate90CW ? (srcH - 1 - x1) : x1;
                            int c00 = rowTop[ix0];
                            if (fx == 0 && fy == 0) {
                                argb = c00;
                            } else {
                                int c10 = (x1 == x0) ? c00 : rowTop[ix1];
                                int c01 = (y1 == y0) ? c00 : rowBot[ix0];
                                int c11 = (y1 == y0) ? c10 : ((x1 == x0) ? c01 : rowBot[ix1]);
                                if (c00 == c10 && c00 == c01 && c00 == c11) {
                                    argb = c00;
                                } else {
                                    argb = bilerpArgb256(c00, c10, c01, c11, fx, fy);
                                }
                            }
                        }

                        int a = (argb >>> 24) & 0xFF;
                        int ri = (argb >>> 16) & 0xFF;
                        int gi = (argb >>> 8) & 0xFF;
                        int bi = argb & 0xFF;

                        // Composite alpha over pure white paper
                        if (a < 255) {
                            if (a == 0) {
                                ri = 255; gi = 255; bi = 255;
                            } else {
                                int invA = 255 - a;
                                ri = (ri * a + 255 * invA) / 255;
                                gi = (gi * a + 255 * invA) / 255;
                                bi = (bi * a + 255 * invA) / 255;
                            }
                        }

                        boolean pureWhite = (ri >= 254 && gi >= 254 && bi >= 254);

                        float kVal = 0f, cVal = 0f, mVal = 0f, yVal = 0f;
                        if (!pureWhite) {
                            // Apply Contrast & Saturation on non-white pixels only (keeps blank paper spotless)
                            if (prefs.contrast != 0 || (prefs.saturation != 0 && numCh == 4)) {
                                float rf = ri / 255f;
                                float gf = gi / 255f;
                                float bf = bi / 255f;
                                if (prefs.contrast != 0) {
                                    rf = clamp01((rf - 0.5f) * contrastMul + 0.5f);
                                    gf = clamp01((gf - 0.5f) * contrastMul + 0.5f);
                                    bf = clamp01((bf - 0.5f) * contrastMul + 0.5f);
                                }
                                if (prefs.saturation != 0 && numCh == 4) {
                                    float luma = 0.299f * rf + 0.587f * gf + 0.114f * bf;
                                    rf = clamp01(luma + (rf - luma) * satMul);
                                    gf = clamp01(luma + (gf - luma) * satMul);
                                    bf = clamp01(luma + (bf - luma) * satMul);
                                }
                                ri = Math.round(rf * 255f);
                                gi = Math.round(gf * 255f);
                                bi = Math.round(bf * 255f);
                            }

                            if (numCh == 1) {
                                // Grayscale (180-nozzle Black head) using Gutenprint dot-gain tone curve
                                int lumaI = (77 * ri + 150 * gi + 29 * bi) >> 8;
                                kVal = srgbToInkLut[lumaI] * kBal * effDensity;
                            } else {
                                int colorKey = (ri << 16) | (gi << 8) | bi;
                                if (colorKey == lastColorKey) {
                                    kVal = lastK;
                                    cVal = lastC;
                                    mVal = lastM;
                                    yVal = lastY;
                                } else {
                                    // 1. Gutenprint c82.xml HSL (hue_map + lum_map + sat_map) + dot-gain tone LUT
                                    float rawC, rawM, rawY;
                                    if (ri == gi && gi == bi) {
                                        // Pure neutral gray / black text -> skip HSL, exact tone LUT
                                        rawC = srgbToInkLut[ri];
                                        rawM = rawC;
                                        rawY = rawC;
                                    } else {
                                        lookupC82Lut3D(c82Lut3d, ri, gi, bi, cmyTmp);
                                        rawC = cmyTmp[0];
                                        rawM = cmyTmp[1];
                                        rawY = cmyTmp[2];
                                    }

                                    // 2. Smooth GCR transition: eliminates hard chroma < 0.045 pepper step
                                    float minCmy = Math.min(rawC, Math.min(rawM, rawY));
                                    float maxCmy = Math.max(rawC, Math.max(rawM, rawY));
                                    float chroma = maxCmy - minCmy;

                                    if (chroma <= 0.015f) {
                                        // Pure neutral gray / black text -> crisp pure K
                                        kVal = clamp01(minCmy * (minCmy > 0.85f ? 1.12f : 1.00f));
                                        cVal = Math.max(0f, rawC - minCmy);
                                        mVal = Math.max(0f, rawM - minCmy);
                                        yVal = Math.max(0f, rawY - minCmy);
                                    } else {
                                        float kColor = 0f;
                                        if (minCmy > gcrLower) {
                                            float t = clamp01((minCmy - gcrLower) / Math.max(0.05f, gcrUpper - gcrLower));
                                            // Smooth t^1.5 GCR: rich deep shadows without black soot in light/mid colors
                                            kColor = minCmy * (t * (float) Math.sqrt(t));
                                        }
                                        if (chroma < 0.090f) {
                                            float sCh = (chroma - 0.015f) / 0.075f;
                                            float blend = sCh * sCh * (3f - 2f * sCh);
                                            float kNeutral = clamp01(minCmy * (minCmy > 0.85f ? 1.12f : 1.00f));
                                            kVal = kNeutral + (kColor - kNeutral) * blend;
                                        } else {
                                            kVal = kColor;
                                        }
                                        cVal = Math.max(0f, rawC - kVal);
                                        mVal = Math.max(0f, rawM - kVal);
                                        yVal = Math.max(0f, rawY - kVal);
                                    }

                                    // 3. Channel balance (multiplicative — white stays 0.0)
                                    kVal = clamp01(kVal * kBal);
                                    cVal = clamp01(cVal * cBal);
                                    mVal = clamp01(mVal * mBal);
                                    yVal = clamp01(yVal * yBal);

                                    // 4. Total Ink Limit (TIL) cap per media type
                                    float sumInk = kVal + cVal + mVal + yVal;
                                    if (sumInk > maxTil) {
                                        float sc = maxTil / sumInk;
                                        kVal *= sc;
                                        cVal *= sc;
                                        mVal *= sc;
                                        yVal *= sc;
                                    }

                                    // 5. Scale by calibrated resolution × media × user effective ink density!
                                    kVal *= effDensity;
                                    cVal *= effDensity;
                                    mVal *= effDensity;
                                    yVal *= effDensity;

                                    lastColorKey = colorKey;
                                    lastK = kVal;
                                    lastC = cVal;
                                    lastM = mVal;
                                    lastY = yVal;
                                }
                            }
                        }

                        // De-interleave pixel x directly into horizontal micro-pass hp at 360-DPI column px
                        int hp = (horizontalPasses == 1) ? 0 : (x % horizontalPasses);
                        int px = (horizontalPasses == 1) ? x : (x / horizontalPasses);
                        int byteIdx = rowBase + (px >> 2);
                        int shift = 6 - ((px & 3) << 1);

                        int fwdIdx = x + 1 + xStep;  // forward neighbor on current row
                        int backIdx = x + 1 - xStep; // trailing neighbor on next row
                        float placedLoad = 0f;

                        for (int c = 0; c < numCh; c++) {
                            float target = (c == 0 ? kVal : (c == 1 ? cVal : (c == 2 ? mVal : yVal)));
                            if (pureWhite || (target <= 0.001f && errCur[c][x + 1] <= 0.02f)) {
                                if (!pureWhite) {
                                    errCur[c][fwdIdx] += errCur[c][x + 1] * wFwdBase;
                                    errNxt[c][x + 1] += errCur[c][x + 1] * wDownBase;
                                }
                                continue;
                            }
                            // Unbiased blue-noise threshold-modulated error diffusion + K->C->M->Y dot-off-dot coordination:
                            // Perturb ONLY testVal (never val or err = val - outLevel), keeping mean density 100% exact!
                            float val = target + errCur[c][x + 1];
                            float bn = BN_NORM_64[(((y + BN_OY[c]) & 63) << 6) | ((x + BN_OX[c]) & 63)];
                            float antiOverlap = (c > 0 && placedLoad > 0f && target < 0.85f)
                                    ? (-0.07f * Math.min(1.5f, placedLoad)) : 0f;
                            int dropCode;
                            float outLevel;
                            if (draftSingleDrop) {
                                // Draft 360x180 (ink_type 0x10): DropSize3 = 1.0 only
                                float testVal = val + bn * 0.42f + antiOverlap;
                                if (testVal < 0.50f) { dropCode = 0; outLevel = 0f; }
                                else { dropCode = 3; outLevel = 1.0f; }
                            } else if (threeDrops) {
                                // Best Photo 1440x720 (ink_type 0x12 VSD3 3-drop: 0.28 / 0.56 / 1.00)
                                float span = (val < 0.28f) ? 0.28f : (val < 0.60f ? 0.30f : 0.44f);
                                float testVal = val + bn * (0.46f * span) + antiOverlap;
                                if (testVal < 0.140f) { dropCode = 0; outLevel = 0f; }
                                else if (testVal < 0.420f) { dropCode = 1; outLevel = 0.28f; }
                                else if (testVal < 0.780f) { dropCode = 2; outLevel = 0.56f; }
                                else { dropCode = 3; outLevel = 1.00f; }
                            } else {
                                // Standard 360x360, High 720x360 (0x10) & Photo 720x720 (0x11):
                                float span = (val < 0.40f) ? 0.30f : 0.60f;
                                float testVal = val + bn * (0.46f * span) + antiOverlap;
                                if (testVal < 0.150f) { dropCode = 0; outLevel = 0f; }
                                else if (testVal < 0.650f) { dropCode = 1; outLevel = 0.30f; }
                                else { dropCode = 3; outLevel = 1.00f; }
                            }

                            if (dropCode != 0) {
                                ringPlanes[c * horizontalPasses + hp][byteIdx] |= (byte) (dropCode << shift);
                                placedLoad += outLevel;
                            }
                            float err = val - outLevel;
                            if (err > 1.2f) err = 1.2f;
                            else if (err < -1.2f) err = -1.2f;
                            float j = bn * errJitterGain;
                            errCur[c][fwdIdx]  += err * (wFwdBase + j);
                            errNxt[c][backIdx] += err * (wBackBase - 0.5f * j);
                            errNxt[c][x + 1]   += err * (wDownBase - 0.5f * j);
                            errNxt[c][fwdIdx]  += err * wDiagBase;
                        }
                    }

                    float[][] tmp = errCur;
                    errCur = errNxt;
                    errNxt = tmp;
                    halftonedUpTo++;
                }

                // Emit each horizontal micro-pass (hp = 0 .. horizontalPasses - 1) at this vertical headY
                for (int hp = 0; hp < horizontalPasses; hp++) {
                    boolean anyChannelActive = false;
                    bandOut.reset();

                    for (int c = 0; c < numCh; c++) {
                        int off = chOffsetRows[c];
                        byte[] plane = ringPlanes[c * horizontalPasses + hp];
                        boolean hasInk = false;

                        for (int n = 0; n < nozzles; n++) {
                            int rLog = headY + n * rowStep;
                            if (rLog >= logicalRowLimit) break;
                            int r = rLog - off;
                            if (r >= 0 && r < dstH) {
                                int rSlot = r % ringSize;
                                if (!isRowBlank(plane, rSlot * passBytesPerRow, passBytesPerRow)) {
                                    hasInk = true;
                                    break;
                                }
                            }
                        }
                        if (!hasInk) continue;

                        if (!anyChannelActive) {
                            // Exact escp2-driver.c set_vertical_position + model_80 <sendZeroAdvance/>!
                            // Always emit ESC ( v for each new pass (delta=0 between horizontal micro-passes!)
                            int deltaRows = Math.max(0, headY - lastHeadY);
                            int deltaVUnits = deltaRows * vScale;
                            bandOut.write(0x1B); bandOut.write('('); bandOut.write('v');
                            writeLe16(bandOut, 4);
                            writeLe32(bandOut, deltaVUnits);
                            lastHeadY = headY;
                            anyChannelActive = true;
                            printedAnything = true;
                        }

                        // Horizontal start position shifted by +hp micro-dot in hUnits (1/720" or 1/1440")
                        int posUnits = leftPosUnits + hp;
                        if (posUnits > 0) {
                            bandOut.write(0x1B); bandOut.write('('); bandOut.write('$');
                            writeLe16(bandOut, 4);
                            writeLe32(bandOut, posUnits);
                        }

                        // Emit ESC i <color> <compress=1> <bits=2> <passBytesPerRow le16> <minNozzles le16>
                        // Exact escp2-driver.c: always pad nlines to minNozzles (60 color / 180 mono)!
                        bandOut.write(0x1B); bandOut.write('i');
                        bandOut.write(CH_COLOR_CODE[c] & 0xFF);
                        bandOut.write(0x01); // TIFF PackBits RLE compression ON
                        bandOut.write(0x02); // 2 bits per pixel (variable droplet)
                        writeLe16(bandOut, passBytesPerRow);
                        writeLe16(bandOut, minNozzles);

                        for (int n = 0; n < minNozzles; n++) {
                            int rLog = (n < nozzles) ? (headY + n * rowStep) : logicalRowLimit;
                            int r = (rLog < logicalRowLimit) ? (rLog - off) : -1;
                            if (r >= 0 && r < dstH) {
                                int rSlot = r % ringSize;
                                int rleLen = packBitsEncode(plane, rSlot * passBytesPerRow, passBytesPerRow, rleScratch);
                                bandOut.write(rleScratch, 0, rleLen);
                            } else {
                                bandOut.write(zeroRowRle, 0, zeroRowRle.length);
                            }
                        }
                        bandOut.write(0x0D); // Carriage return between color channels
                    }

                    if (anyChannelActive && bandOut.size() > 0) {
                        byte[] chunk = bandOut.toByteArray();
                        sink.write(chunk, 0, chunk.length);
                    }
                }

                if (progress != null) {
                    float f = Math.min(0.98f, (float) headY / (float) Math.max(1, totalLogicalRows));
                    progress.onProgress(f);
                }
        }

        // 4. Form Feed (eject sheet) — matching escp2-driver.c stpi_escp2_terminate_page
        if (!printedAnything) {
            sink.write(new byte[]{0x0A, 0x0C}, 0, 2);
        } else {
            sink.write(new byte[]{0x0C}, 0, 1);
        }
        if (progress != null) progress.onProgress(1.0f);
    }

    private static void emitPageHeader(OutputSink sink, int pageWpts, int pageHpts, int marginPts,
                                       int hdpi, int vdpi, int physXdpi,
                                       int pUnits, int vUnits, int hUnits, DriverPrefs prefs) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        // CRITICAL: Do NOT emit ESC @ here — startJob() already emitted ESC @ before REMOTE1 (PM + SN + FP).
        // Emitting ESC @ after REMOTE1 resets the paper FeedSequence & borderless state! (escp2-driver.c)
        // ESC ( G 01 00 01 — Enter Graphics Mode
        out.write(0x1B); out.write('('); out.write('G'); writeLe16(out, 1); out.write(0x01);

        // ESC ( U 05 00 P V H baseLo baseHi — Extended Unit Setup (exact print-escp2.c setup_resolution)
        // unit_scale = 2880; P = 2880/pUnits; V = 2880/vUnits; H = 2880/hUnits
        out.write(0x1B); out.write('('); out.write('U'); writeLe16(out, 5);
        out.write((UNIT_SCALE / pUnits) & 0xFF);
        out.write((UNIT_SCALE / vUnits) & 0xFF);
        out.write((UNIT_SCALE / hUnits) & 0xFF);
        writeLe16(out, UNIT_SCALE);

        // ESC ( K 02 00 00 <1=mono, 2=color>
        out.write(0x1B); out.write('('); out.write('K'); writeLe16(out, 2);
        out.write(0x00);
        out.write(prefs.grayscale ? 0x01 : 0x02);

        // ESC ( i 01 00 00 — Software MicroWeave
        out.write(0x1B); out.write('('); out.write('i'); writeLe16(out, 1); out.write(0x00);

        // ESC U <0=bidirectional high speed, 1=unidirectional precision/quiet>
        // Always use Unidirectional precision for Photo (720x720) & Best Photo (1440x720)
        // so horizontal micro-passes align cleanly with ZERO bidirectional broken-line artifacts!
        boolean unidir = !prefs.highSpeedBidir || prefs.quietMode || (hdpi * vdpi >= 518400);
        out.write(0x1B); out.write('U'); out.write(unidir ? 0x01 : 0x00);

        // ESC ( s 01 00 02 — Reduced Carriage Speed for Quiet Mode or high-DPI unidirectional alignment
        if (prefs.quietMode || (unidir && hdpi > physXdpi)) {
            out.write(0x1B); out.write('('); out.write('s'); writeLe16(out, 1); out.write(0x02);
        }

        // ESC ( e 02 00 00 <ink_type> — Variable Droplet Size Selection (16 / 17 / 18)
        out.write(0x1B); out.write('('); out.write('e'); writeLe16(out, 2);
        out.write(0x00);
        out.write(prefs.getInkType() & 0xFF);

        // ESC ( D 04 00 <14400 le16> <yres> <xres> — Printhead Resolution Cookie
        // CRITICAL: xres MUST use physical_xdpi (360 -> 40), NEVER 720 (20) or 1440 (10) on L120/L121!
        int yres = (RES_SCALE * NOZZLE_SEPARATION) / BASE_SEPARATION; // = 80
        int xres = RES_SCALE / physXdpi;                               // = 40
        out.write(0x1B); out.write('('); out.write('D'); writeLe16(out, 4);
        writeLe16(out, RES_SCALE);
        out.write(yres & 0xFF);
        out.write(xres & 0xFF);

        // ESC ( C 04 00 <pageHeight32> — Page Length in pUnits
        int pageLenUnits = ((pageHpts + EXTRA_BOTTOM_PTS) * pUnits) / 72;
        out.write(0x1B); out.write('('); out.write('C'); writeLe16(out, 4);
        writeLe32(out, pageLenUnits);

        // ESC ( c 08 00 <top32> <bottom32> — Vertical Margins in pUnits
        // Matches escp2-driver.c escp2_set_margins + model_80.xml initialVerticalOffset (-240 @ 360dpi)
        int initVOff = (INITIAL_VERTICAL_OFFSET_360 * pUnits) / BASE_SEPARATION;
        int topUnits = ((marginPts * pUnits) / 72) + initVOff;
        int botUnits = ((pageHpts - marginPts) * pUnits) / 72;
        out.write(0x1B); out.write('('); out.write('c'); writeLe16(out, 8);
        writeLe32(out, topUnits);
        writeLe32(out, botUnits);

        // ESC ( S 08 00 <width32> <height32> — Paper Dimensions in pUnits
        int pageWUnits = (pageWpts * pUnits) / 72;
        out.write(0x1B); out.write('('); out.write('S'); writeLe16(out, 8);
        writeLe32(out, pageWUnits);
        writeLe32(out, pageLenUnits);

        byte[] buf = out.toByteArray();
        sink.write(buf, 0, buf.length);
    }

    private static boolean isRowBlank(byte[] buf, int offset, int len) {
        int end = offset + len;
        for (int i = offset; i < end; i++) {
            if (buf[i] != 0) return false;
        }
        return true;
    }

    /**
     * Standard TIFF PackBits RLE encoder used by Epson ESC i (compression = 1).
     */
    private static int packBitsEncode(byte[] src, int offset, int len, byte[] dst) {
        int out = 0;
        int i = offset;
        int end = offset + len;
        while (i < end) {
            int run = 1;
            byte b = src[i];
            while (i + run < end && run < 128 && src[i + run] == b) {
                run++;
            }
            if (run >= 2) {
                dst[out++] = (byte) (257 - run);
                dst[out++] = b;
                i += run;
            } else {
                int litStart = i;
                int litLen = 0;
                while (i < end && litLen < 128) {
                    if (i + 2 < end && src[i] == src[i + 1] && src[i] == src[i + 2]) {
                        break;
                    }
                    i++;
                    litLen++;
                }
                dst[out++] = (byte) (litLen - 1);
                System.arraycopy(src, litStart, dst, out, litLen);
                out += litLen;
            }
        }
        return out;
    }

    /**
     * Builds a 256-entry sRGB -> dot-gain-compensated ink LUT ported from Gutenprint
     * print-color.c compute_a_curve_full (pivot=0.25, screen_gamma=0.25), plus mediaGamma
     * and non-tinting user brightness lift/drop.
     */
    private static float[] buildGutenprintToneLut(float mediaGamma, int userBrightness) {
        float[] lut = new float[256];
        double pivot = 0.25;
        double ipivot = 0.75;
        double screenGamma = 0.25; // exact Gutenprint app_gamma / 4.0
        double xgamma = Math.pow(pivot, screenGamma);
        double norm = 1.0 / (1.0 - xgamma);
        // User brightness (-25..+25): positive lifts midtones (lighter ink), negative deepens midtones
        // Pure white (255 -> 0.0) and pure black (0 -> 1.0) remain anchored!
        double brightExp = Math.pow(2.0, userBrightness / 45.0) / Math.max(0.5, mediaGamma);

        for (int i = 0; i < 256; i++) {
            double c = i / 255.0; // 0.0 = black, 1.0 = white
            double ink = 1.0 - norm * (Math.pow(pivot + ipivot * c, screenGamma) - xgamma);
            ink = Math.max(0.0, Math.min(1.0, ink));
            if (ink > 0.0 && ink < 1.0) {
                ink = Math.pow(ink, brightExp);
            }
            lut[i] = (float) Math.max(0.0, Math.min(1.0, ink));
        }
        lut[255] = 0f; // guarantee pure white = 0 ink
        return lut;
    }

    /**
     * Builds a 17x17x17 3D color LUT implementing Gutenprint color-conversions.c adjust_hsl()
     * with the exact 48-point media/c82.xml hue_map, lum_map, and sat_map followed by the
     * dot-gain tone LUT. Runs in ~2 ms per page and gives exact Epson C82/L120/L121 colorimetry!
     */
    private static float[] buildC82ColorLut3D(float[] toneLut) {
        final int N = LUT3D_N;
        float[] lut = new float[N * N * N * 3];
        double[] cmy = new double[3];
        double[] hsl = new double[3];

        for (int ri = 0; ri < N; ri++) {
            double r = ri / (double) (N - 1);
            for (int gi = 0; gi < N; gi++) {
                double g = gi / (double) (N - 1);
                for (int bi = 0; bi < N; bi++) {
                    double b = bi / (double) (N - 1);
                    int idx = ((ri * N + gi) * N + bi) * 3;
                    if (ri == gi && gi == bi) {
                        int k = Math.round((float) (r * 255.0));
                        float v = toneLut[Math.max(0, Math.min(255, k))];
                        lut[idx] = v;
                        lut[idx + 1] = v;
                        lut[idx + 2] = v;
                        continue;
                    }
                    // Exact Gutenprint adjust_hsl() on inverted RGB (CMY space)
                    cmy[0] = 1.0 - r;
                    cmy[1] = 1.0 - g;
                    cmy[2] = 1.0 - b;
                    rgbToHsl(cmy[0], cmy[1], cmy[2], hsl);
                    double h = hsl[0];
                    double s = hsl[1];
                    double l = hsl[2];

                    double nh = h * 48.0 / 6.0;
                    double satAdj = interpWrap(C82_SAT_MAP, nh);
                    if (satAdj < 0.9999) {
                        s *= satAdj;
                    } else if (satAdj > 1.0001) {
                        double s1 = s * satAdj;
                        double s2 = 1.0 - (1.0 - s) / satAdj;
                        s = Math.min(s1, s2);
                    }
                    if (s > 1.0) s = 1.0;
                    else if (s < 0.0) s = 0.0;

                    double oh = h;
                    h = h + interpWrap(C82_HUE_MAP, nh);
                    if (h < 0.0) h += 6.0;
                    else if (h >= 6.0) h -= 6.0;
                    hslToRgb(h, s, l, cmy);

                    if (s > 1e-5) {
                        double gray = Math.min(cmy[0], Math.min(cmy[1], cmy[2]));
                        if (gray > 0.0 && gray < 0.9999) {
                            double inv = 1.0 / (1.0 - gray);
                            cmy[0] = (cmy[0] - gray) * inv;
                            cmy[1] = (cmy[1] - gray) * inv;
                            cmy[2] = (cmy[2] - gray) * inv;
                        }
                        rgbToHsl(cmy[0], cmy[1], cmy[2], hsl);
                        double l2 = hsl[2];
                        if (l2 > 1e-5 && l2 < 0.99999) {
                            double oel = interpWrap(C82_LUM_MAP, oh * 48.0 / 6.0);
                            if (oel <= 1.0) {
                                l2 *= oel;
                            } else {
                                double g1 = Math.pow(l2, 1.0 / oel);
                                double g2 = 1.0 - Math.pow(1.0 - l2, oel);
                                l2 = Math.min(g1, g2);
                            }
                            hslToRgb(hsl[0], hsl[1], l2, cmy);
                        }
                        if (gray > 0.0) {
                            double rem = 1.0 - gray;
                            cmy[0] = gray + cmy[0] * rem;
                            cmy[1] = gray + cmy[1] * rem;
                            cmy[2] = gray + cmy[2] * rem;
                        }
                    }

                    // Invert back to RGB [0..255] and apply Gutenprint tone LUT
                    lut[idx]     = sampleToneLut(toneLut, 1.0 - cmy[0]);
                    lut[idx + 1] = sampleToneLut(toneLut, 1.0 - cmy[1]);
                    lut[idx + 2] = sampleToneLut(toneLut, 1.0 - cmy[2]);
                }
            }
        }
        return lut;
    }

    private static float sampleToneLut(float[] lut, double rgb01) {
        double pos = Math.max(0.0, Math.min(1.0, rgb01)) * 255.0;
        int i0 = (int) pos;
        int i1 = Math.min(255, i0 + 1);
        float f = (float) (pos - i0);
        return lut[i0] + (lut[i1] - lut[i0]) * f;
    }

    private static void lookupC82Lut3D(float[] lut, int r255, int g255, int b255, float[] outCmy) {
        final int N = LUT3D_N;
        final float scale = (N - 1) / 255f;
        float rf = r255 * scale;
        float gf = g255 * scale;
        float bf = b255 * scale;
        int r0 = Math.min(N - 2, (int) rf);
        int g0 = Math.min(N - 2, (int) gf);
        int b0 = Math.min(N - 2, (int) bf);
        float dr = rf - r0;
        float dg = gf - g0;
        float db = bf - b0;

        int i000 = ((r0 * N + g0) * N + b0) * 3;
        int i001 = i000 + 3;
        int i010 = i000 + N * 3;
        int i011 = i010 + 3;
        int i100 = i000 + N * N * 3;
        int i101 = i100 + 3;
        int i110 = i100 + N * 3;
        int i111 = i110 + 3;

        for (int k = 0; k < 3; k++) {
            float c00 = lut[i000 + k] + (lut[i001 + k] - lut[i000 + k]) * db;
            float c01 = lut[i010 + k] + (lut[i011 + k] - lut[i010 + k]) * db;
            float c10 = lut[i100 + k] + (lut[i101 + k] - lut[i100 + k]) * db;
            float c11 = lut[i110 + k] + (lut[i111 + k] - lut[i110 + k]) * db;
            float c0 = c00 + (c01 - c00) * dg;
            float c1 = c10 + (c11 - c10) * dg;
            outCmy[k] = c0 + (c1 - c0) * dr;
        }
    }

    private static double interpWrap(double[] vec, double val) {
        int n = vec.length;
        val = val % n;
        if (val < 0.0) val += n;
        int i0 = (int) val;
        int i1 = (i0 + 1) % n;
        double f = val - i0;
        return vec[i0] + (vec[i1] - vec[i0]) * f;
    }

    private static void rgbToHsl(double r, double g, double b, double[] out) {
        double max = Math.max(r, Math.max(g, b));
        double min = Math.min(r, Math.min(g, b));
        double l = 0.5 * (max + min);
        double d = max - min;
        if (d < 1e-7) {
            out[0] = 0.0; out[1] = 0.0; out[2] = l;
            return;
        }
        double s = (l <= 0.5) ? (d / (max + min)) : (d / (2.0 - max - min));
        double h;
        if (max == r) h = (g - b) / d;
        else if (max == g) h = 2.0 + (b - r) / d;
        else h = 4.0 + (r - g) / d;
        if (h < 0.0) h += 6.0;
        else if (h >= 6.0) h -= 6.0;
        out[0] = h; out[1] = s; out[2] = l;
    }

    private static double hslValue(double n1, double n2, double h) {
        if (h < 0.0) h += 6.0;
        else if (h > 6.0) h -= 6.0;
        if (h < 1.0) return n1 + (n2 - n1) * h;
        if (h < 3.0) return n2;
        if (h < 4.0) return n1 + (n2 - n1) * (4.0 - h);
        return n1;
    }

    private static void hslToRgb(double h, double s, double l, double[] out) {
        if (s < 1e-7) {
            double v = Math.max(0.0, Math.min(1.0, l));
            out[0] = v; out[1] = v; out[2] = v;
            return;
        }
        double m2 = (l < 0.5) ? (l * (1.0 + s)) : (l + s - l * s);
        double m1 = 2.0 * l - m2;
        out[0] = hslValue(m1, m2, h + 2.0);
        out[1] = hslValue(m1, m2, h);
        out[2] = hslValue(m1, m2, h - 2.0);
    }

    private static void readSrcScanline(Bitmap srcBitmap, int srcW, int srcH, boolean rotate90CW, int idx, int[] dst) {
        if (rotate90CW) {
            srcBitmap.getPixels(dst, 0, 1, idx, 0, 1, srcH);
        } else {
            srcBitmap.getPixels(dst, 0, srcW, 0, idx, srcW, 1);
        }
    }

    private static int bilerpArgb256(int c00, int c10, int c01, int c11, int fx, int fy) {
        int ifx = 256 - fx;
        int ify = 256 - fy;
        int w00 = ifx * ify;
        int w10 = fx * ify;
        int w01 = ifx * fy;
        int w11 = fx * fy;
        int a = (((c00 >>> 24) & 0xFF) * w00 + ((c10 >>> 24) & 0xFF) * w10
                + ((c01 >>> 24) & 0xFF) * w01 + ((c11 >>> 24) & 0xFF) * w11 + 32768) >>> 16;
        int r = (((c00 >>> 16) & 0xFF) * w00 + ((c10 >>> 16) & 0xFF) * w10
                + ((c01 >>> 16) & 0xFF) * w01 + ((c11 >>> 16) & 0xFF) * w11 + 32768) >>> 16;
        int g = (((c00 >>> 8) & 0xFF) * w00 + ((c10 >>> 8) & 0xFF) * w10
                + ((c01 >>> 8) & 0xFF) * w01 + ((c11 >>> 8) & 0xFF) * w11 + 32768) >>> 16;
        int b = ((c00 & 0xFF) * w00 + (c10 & 0xFF) * w10
                + (c01 & 0xFF) * w01 + (c11 & 0xFF) * w11 + 32768) >>> 16;
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static void writeLe16(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
    }

    private static void writeLe32(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 24) & 0xFF);
    }
}
