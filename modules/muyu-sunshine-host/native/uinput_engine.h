#pragma once

#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <stdint.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#include <pthread.h>

#define ULOGI(...) __android_log_print(ANDROID_LOG_INFO, "MuyuSunshineInput", __VA_ARGS__)
#define ULOGW(...) __android_log_print(ANDROID_LOG_WARN, "MuyuSunshineInput", __VA_ARGS__)

// Moonlight Multi-Controller button bitmask (from Limelight.h)
static constexpr uint32_t ML_BTN_UP     = 0x0001;
static constexpr uint32_t ML_BTN_DOWN   = 0x0002;
static constexpr uint32_t ML_BTN_LEFT   = 0x0004;
static constexpr uint32_t ML_BTN_RIGHT  = 0x0008;
static constexpr uint32_t ML_BTN_PLAY   = 0x0010; // Start
static constexpr uint32_t ML_BTN_BACK   = 0x0020; // Select/Back
static constexpr uint32_t ML_BTN_LS_CLK = 0x0040;
static constexpr uint32_t ML_BTN_RS_CLK = 0x0080;
static constexpr uint32_t ML_BTN_LB     = 0x0100;
static constexpr uint32_t ML_BTN_RB     = 0x0200;
static constexpr uint32_t ML_BTN_HOME   = 0x0400; // Guide/Mode
static constexpr uint32_t ML_BTN_A      = 0x1000;
static constexpr uint32_t ML_BTN_B      = 0x2000;
static constexpr uint32_t ML_BTN_X      = 0x4000;
static constexpr uint32_t ML_BTN_Y      = 0x8000;

class UinputEngine {
public:
    static constexpr int MAX_TOUCH_SLOTS = 10;
    static constexpr int TOUCH_MAX_X = 32000;
    static constexpr int TOUCH_MAX_Y = 21360;

    UinputEngine() {
        pthread_mutex_init(&mu_, nullptr);
        for (int i = 0; i < MAX_TOUCH_SLOTS; i++) {
            slotActive_[i] = false;
            slotPointerId_[i] = 0;
        }
    }

    ~UinputEngine() {
        destroyAll();
        pthread_mutex_destroy(&mu_);
    }

    struct LockGuard {
        pthread_mutex_t* m;
        LockGuard(pthread_mutex_t* mu) : m(mu) { pthread_mutex_lock(m); }
        ~LockGuard() { pthread_mutex_unlock(m); }
    };

    void setTouchResolution(int w, int h) {
        LockGuard lk(&mu_);
        touchMaxX_ = (w >= 320 && w <= 8192) ? w : TOUCH_MAX_X;
        touchMaxY_ = (h >= 320 && h <= 8192) ? h : TOUCH_MAX_Y;
    }

    void initAll() {
        LockGuard lk(&mu_);
        if (fdGamepad_ < 0) fdGamepad_ = createXbox360Gamepad();
        if (fdMouse_ < 0) fdMouse_ = createMouse();
        if (fdKeyboard_ < 0) fdKeyboard_ = createKeyboard();
        if (fdTouch_ < 0) fdTouch_ = createTouchscreen(touchMaxX_, touchMaxY_);
        ULOGI("uinput devices ready (%dx%d): pad=%d mouse=%d kbd=%d touch=%d",
              touchMaxX_, touchMaxY_, fdGamepad_, fdMouse_, fdKeyboard_, fdTouch_);
    }

    void destroyAll() {
        LockGuard lk(&mu_);
        destroyDev(fdGamepad_);
        destroyDev(fdMouse_);
        destroyDev(fdKeyboard_);
        destroyDev(fdTouch_);
        for (int i = 0; i < MAX_TOUCH_SLOTS; i++) {
            slotActive_[i] = false;
            slotPointerId_[i] = 0;
        }
    }

    void injectGamepad(uint32_t buttons, uint8_t lt, uint8_t rt,
                       int16_t lx, int16_t ly, int16_t rx, int16_t ry) {
        LockGuard lk(&mu_);
        if (fdGamepad_ < 0) fdGamepad_ = createXbox360Gamepad();
        if (fdGamepad_ < 0) return;

        emit(fdGamepad_, EV_KEY, BTN_SOUTH, (buttons & ML_BTN_A) ? 1 : 0);
        emit(fdGamepad_, EV_KEY, BTN_EAST,  (buttons & ML_BTN_B) ? 1 : 0);
        emit(fdGamepad_, EV_KEY, BTN_NORTH, (buttons & ML_BTN_X) ? 1 : 0);
        emit(fdGamepad_, EV_KEY, BTN_WEST,  (buttons & ML_BTN_Y) ? 1 : 0);
        emit(fdGamepad_, EV_KEY, BTN_TL,    (buttons & ML_BTN_LB) ? 1 : 0);
        emit(fdGamepad_, EV_KEY, BTN_TR,    (buttons & ML_BTN_RB) ? 1 : 0);
        emit(fdGamepad_, EV_KEY, BTN_SELECT,(buttons & ML_BTN_BACK) ? 1 : 0);
        emit(fdGamepad_, EV_KEY, BTN_START, (buttons & ML_BTN_PLAY) ? 1 : 0);
        emit(fdGamepad_, EV_KEY, BTN_MODE,  (buttons & ML_BTN_HOME) ? 1 : 0);
        emit(fdGamepad_, EV_KEY, BTN_THUMBL,(buttons & ML_BTN_LS_CLK) ? 1 : 0);
        emit(fdGamepad_, EV_KEY, BTN_THUMBR,(buttons & ML_BTN_RS_CLK) ? 1 : 0);

        int hatX = ((buttons & ML_BTN_RIGHT) ? 1 : 0) - ((buttons & ML_BTN_LEFT) ? 1 : 0);
        int hatY = ((buttons & ML_BTN_DOWN) ? 1 : 0) - ((buttons & ML_BTN_UP) ? 1 : 0);
        emit(fdGamepad_, EV_ABS, ABS_HAT0X, hatX);
        emit(fdGamepad_, EV_ABS, ABS_HAT0Y, hatY);

        // XInput Y-axis (+32767 = UP) -> Linux evdev ABS_Y (-32768 = UP)
        int32_t evLy = (ly == -32768) ? 32767 : -static_cast<int32_t>(ly);
        int32_t evRy = (ry == -32768) ? 32767 : -static_cast<int32_t>(ry);
        emit(fdGamepad_, EV_ABS, ABS_X, lx);
        emit(fdGamepad_, EV_ABS, ABS_Y, evLy);
        emit(fdGamepad_, EV_ABS, ABS_RX, rx);
        emit(fdGamepad_, EV_ABS, ABS_RY, evRy);
        emit(fdGamepad_, EV_ABS, ABS_Z, lt);
        emit(fdGamepad_, EV_ABS, ABS_RZ, rt);
        emit(fdGamepad_, EV_SYN, SYN_REPORT, 0);
    }

    void injectMouseRel(int16_t dx, int16_t dy) {
        LockGuard lk(&mu_);
        if (fdMouse_ < 0) fdMouse_ = createMouse();
        if (fdMouse_ < 0) return;
        if (dx != 0) emit(fdMouse_, EV_REL, REL_X, dx);
        if (dy != 0) emit(fdMouse_, EV_REL, REL_Y, dy);
        emit(fdMouse_, EV_SYN, SYN_REPORT, 0);
    }

    void injectMouseAbs(int16_t x, int16_t y, int16_t refW, int16_t refH) {
        if (refW <= 0 || refH <= 0) return;
        float nx = static_cast<float>(x) / static_cast<float>(refW);
        float ny = static_cast<float>(y) / static_cast<float>(refH);
        if (nx < 0.f) nx = 0.f; else if (nx > 1.f) nx = 1.f;
        if (ny < 0.f) ny = 0.f; else if (ny > 1.f) ny = 1.f;
        lastAbsX_ = nx;
        lastAbsY_ = ny;
        // If left button is currently held on absolute pointer, update touch slot 0
        if (absTouchDown_) {
            injectTouch(0x02 /* MOVE */, 0xFFFF0001u, nx, ny);
        }
    }

    void injectMouseButton(uint8_t btn, bool down) {
        LockGuard lk(&mu_);
        if (fdMouse_ < 0) fdMouse_ = createMouse();
        if (fdMouse_ < 0) return;
        int code = BTN_LEFT;
        switch (btn) {
            case 1: code = BTN_LEFT; break;
            case 2: code = BTN_MIDDLE; break;
            case 3: code = BTN_RIGHT; break;
            case 4: code = BTN_SIDE; break;
            case 5: code = BTN_EXTRA; break;
            default: return;
        }
        emit(fdMouse_, EV_KEY, code, down ? 1 : 0);
        emit(fdMouse_, EV_SYN, SYN_REPORT, 0);
    }

    void injectMouseScroll(int16_t clicks, bool horizontal) {
        LockGuard lk(&mu_);
        if (fdMouse_ < 0) fdMouse_ = createMouse();
        if (fdMouse_ < 0) return;
        int steps = clicks / 120;
        if (steps == 0 && clicks != 0) steps = (clicks > 0) ? 1 : -1;
        emit(fdMouse_, EV_REL, horizontal ? REL_HWHEEL : REL_WHEEL, steps);
        emit(fdMouse_, EV_SYN, SYN_REPORT, 0);
    }

    // eventType: 1=DOWN, 2=UP, 3=MOVE, 4=CANCEL (per Moonlight LI_TOUCH_EVENT_*)
    void injectTouch(uint8_t eventType, uint32_t pointerId, float normX, float normY) {
        LockGuard lk(&mu_);
        if (fdTouch_ < 0) fdTouch_ = createTouchscreen(touchMaxX_, touchMaxY_);
        if (fdTouch_ < 0) return;

        if (normX < 0.f) normX = 0.f; else if (normX > 1.f) normX = 1.f;
        if (normY < 0.f) normY = 0.f; else if (normY > 1.f) normY = 1.f;
        int px = static_cast<int>(normX * touchMaxX_);
        int py = static_cast<int>(normY * touchMaxY_);

        int slot = findOrAllocSlot(pointerId, eventType == 1 || eventType == 3);
        if (slot < 0) return;

        if (eventType == 1 /* DOWN */ || eventType == 3 /* MOVE */) {
            bool wasActive = slotActive_[slot];
            slotActive_[slot] = true;
            slotPointerId_[slot] = pointerId;
            emit(fdTouch_, EV_ABS, ABS_MT_SLOT, slot);
            if (!wasActive) {
                emit(fdTouch_, EV_ABS, ABS_MT_TRACKING_ID, nextTrackingId_++);
                if (nextTrackingId_ > 65000) nextTrackingId_ = 1;
            }
            emit(fdTouch_, EV_ABS, ABS_MT_POSITION_X, px);
            emit(fdTouch_, EV_ABS, ABS_MT_POSITION_Y, py);
            emit(fdTouch_, EV_KEY, BTN_TOUCH, 1);
            emit(fdTouch_, EV_SYN, SYN_REPORT, 0);
        } else if (eventType == 2 /* UP */ || eventType == 4 /* CANCEL */) {
            slotActive_[slot] = false;
            emit(fdTouch_, EV_ABS, ABS_MT_SLOT, slot);
            emit(fdTouch_, EV_ABS, ABS_MT_TRACKING_ID, -1);
            bool anyActive = false;
            for (int i = 0; i < MAX_TOUCH_SLOTS; i++) {
                if (slotActive_[i]) { anyActive = true; break; }
            }
            if (!anyActive) {
                emit(fdTouch_, EV_KEY, BTN_TOUCH, 0);
            }
            emit(fdTouch_, EV_SYN, SYN_REPORT, 0);
        }
    }

    void injectKey(int16_t winVk, bool down) {
        LockGuard lk(&mu_);
        if (fdKeyboard_ < 0) fdKeyboard_ = createKeyboard();
        if (fdKeyboard_ < 0) return;
        int linuxKey = mapWinVkToLinux(winVk & 0xFF);
        if (linuxKey <= 0) return;
        emit(fdKeyboard_, EV_KEY, linuxKey, down ? 1 : 0);
        emit(fdKeyboard_, EV_SYN, SYN_REPORT, 0);
    }

private:
    pthread_mutex_t mu_;
    int fdGamepad_ = -1;
    int fdMouse_ = -1;
    int fdKeyboard_ = -1;
    int fdTouch_ = -1;
    bool slotActive_[MAX_TOUCH_SLOTS];
    uint32_t slotPointerId_[MAX_TOUCH_SLOTS];
    int nextTrackingId_ = 1;
    int touchMaxX_ = TOUCH_MAX_X;
    int touchMaxY_ = TOUCH_MAX_Y;
    float lastAbsX_ = 0.5f;
    float lastAbsY_ = 0.5f;
    bool absTouchDown_ = false;

    int findOrAllocSlot(uint32_t pointerId, bool allowAlloc) {
        for (int i = 0; i < MAX_TOUCH_SLOTS; i++) {
            if (slotActive_[i] && slotPointerId_[i] == pointerId) return i;
        }
        if (!allowAlloc) return -1;
        for (int i = 0; i < MAX_TOUCH_SLOTS; i++) {
            if (!slotActive_[i]) return i;
        }
        return -1;
    }

    static void emit(int fd, uint16_t type, uint16_t code, int32_t val) {
        struct input_event ev;
        memset(&ev, 0, sizeof(ev));
        ev.type = type;
        ev.code = code;
        ev.value = val;
        (void)write(fd, &ev, sizeof(ev));
    }

    static void destroyDev(int& fd) {
        if (fd >= 0) {
            ioctl(fd, UI_DEV_DESTROY);
            close(fd);
            fd = -1;
        }
    }

    static int openUinput() {
        int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
        if (fd < 0) ULOGW("open(/dev/uinput) failed: errno=%d", errno);
        return fd;
    }

    static void setAbs(int fd, uint16_t code, int32_t minV, int32_t maxV, int32_t fuzz, int32_t flat) {
        ioctl(fd, UI_SET_ABSBIT, code);
        struct uinput_abs_setup abs;
        memset(&abs, 0, sizeof(abs));
        abs.code = code;
        abs.absinfo.minimum = minV;
        abs.absinfo.maximum = maxV;
        abs.absinfo.fuzz = fuzz;
        abs.absinfo.flat = flat;
        ioctl(fd, UI_ABS_SETUP, &abs);
    }

    static int createXbox360Gamepad() {
        int fd = openUinput();
        if (fd < 0) return -1;
        ioctl(fd, UI_SET_EVBIT, EV_KEY);
        ioctl(fd, UI_SET_EVBIT, EV_ABS);
        static const int btns[] = {
            BTN_SOUTH, BTN_EAST, BTN_NORTH, BTN_WEST,
            BTN_TL, BTN_TR, BTN_SELECT, BTN_START, BTN_MODE,
            BTN_THUMBL, BTN_THUMBR
        };
        for (int b : btns) ioctl(fd, UI_SET_KEYBIT, b);
        setAbs(fd, ABS_X, -32768, 32767, 16, 128);
        setAbs(fd, ABS_Y, -32768, 32767, 16, 128);
        setAbs(fd, ABS_RX, -32768, 32767, 16, 128);
        setAbs(fd, ABS_RY, -32768, 32767, 16, 128);
        setAbs(fd, ABS_Z, 0, 255, 0, 0);
        setAbs(fd, ABS_RZ, 0, 255, 0, 0);
        setAbs(fd, ABS_HAT0X, -1, 1, 0, 0);
        setAbs(fd, ABS_HAT0Y, -1, 1, 0, 0);
        ioctl(fd, UI_SET_PHYS, "muyu-sunshine-pad");

        struct uinput_setup us;
        memset(&us, 0, sizeof(us));
        us.id.bustype = BUS_USB;
        us.id.vendor = 0x045e;
        us.id.product = 0x028e;
        us.id.version = 0x0110;
        strncpy(us.name, "Microsoft X-Box 360 pad", UINPUT_MAX_NAME_SIZE - 1);
        if (ioctl(fd, UI_DEV_SETUP, &us) < 0 || ioctl(fd, UI_DEV_CREATE) < 0) {
            close(fd);
            return -1;
        }
        return fd;
    }

    static int createMouse() {
        int fd = openUinput();
        if (fd < 0) return -1;
        ioctl(fd, UI_SET_EVBIT, EV_KEY);
        ioctl(fd, UI_SET_EVBIT, EV_REL);
        ioctl(fd, UI_SET_KEYBIT, BTN_LEFT);
        ioctl(fd, UI_SET_KEYBIT, BTN_RIGHT);
        ioctl(fd, UI_SET_KEYBIT, BTN_MIDDLE);
        ioctl(fd, UI_SET_KEYBIT, BTN_SIDE);
        ioctl(fd, UI_SET_KEYBIT, BTN_EXTRA);
        ioctl(fd, UI_SET_RELBIT, REL_X);
        ioctl(fd, UI_SET_RELBIT, REL_Y);
        ioctl(fd, UI_SET_RELBIT, REL_WHEEL);
        ioctl(fd, UI_SET_RELBIT, REL_HWHEEL);
        ioctl(fd, UI_SET_PHYS, "muyu-sunshine-mouse");

        struct uinput_setup us;
        memset(&us, 0, sizeof(us));
        us.id.bustype = BUS_VIRTUAL;
        us.id.vendor = 0x18d1;
        us.id.product = 0x5011;
        us.id.version = 1;
        strncpy(us.name, "Muyu Sunshine Mouse", UINPUT_MAX_NAME_SIZE - 1);
        if (ioctl(fd, UI_DEV_SETUP, &us) < 0 || ioctl(fd, UI_DEV_CREATE) < 0) {
            close(fd);
            return -1;
        }
        return fd;
    }

    static int createTouchscreen(int maxX, int maxY) {
        int fd = openUinput();
        if (fd < 0) return -1;
        ioctl(fd, UI_SET_EVBIT, EV_KEY);
        ioctl(fd, UI_SET_EVBIT, EV_ABS);
        ioctl(fd, UI_SET_PROPBIT, INPUT_PROP_DIRECT);
        ioctl(fd, UI_SET_KEYBIT, BTN_TOUCH);
        setAbs(fd, ABS_MT_SLOT, 0, MAX_TOUCH_SLOTS - 1, 0, 0);
        setAbs(fd, ABS_MT_TRACKING_ID, 0, 65535, 0, 0);
        setAbs(fd, ABS_MT_POSITION_X, 0, maxX, 0, 0);
        setAbs(fd, ABS_MT_POSITION_Y, 0, maxY, 0, 0);
        ioctl(fd, UI_SET_PHYS, "muyu-sunshine-touch");

        struct uinput_setup us;
        memset(&us, 0, sizeof(us));
        us.id.bustype = BUS_VIRTUAL;
        us.id.vendor = 0x18d1;
        us.id.product = 0x5012;
        us.id.version = 1;
        strncpy(us.name, "Muyu Sunshine Touch", UINPUT_MAX_NAME_SIZE - 1);
        if (ioctl(fd, UI_DEV_SETUP, &us) < 0 || ioctl(fd, UI_DEV_CREATE) < 0) {
            close(fd);
            return -1;
        }
        return fd;
    }

    static int createKeyboard() {
        int fd = openUinput();
        if (fd < 0) return -1;
        ioctl(fd, UI_SET_EVBIT, EV_KEY);
        for (int k = 1; k < 248; k++) {
            ioctl(fd, UI_SET_KEYBIT, k);
        }
        ioctl(fd, UI_SET_PHYS, "muyu-sunshine-kbd");
        struct uinput_setup us;
        memset(&us, 0, sizeof(us));
        us.id.bustype = BUS_VIRTUAL;
        us.id.vendor = 0x18d1;
        us.id.product = 0x5013;
        us.id.version = 1;
        strncpy(us.name, "Muyu Sunshine Keyboard", UINPUT_MAX_NAME_SIZE - 1);
        if (ioctl(fd, UI_DEV_SETUP, &us) < 0 || ioctl(fd, UI_DEV_CREATE) < 0) {
            close(fd);
            return -1;
        }
        return fd;
    }

    static int mapWinVkToLinux(int vk) {
        switch (vk) {
            case 0x08: return KEY_BACKSPACE;
            case 0x09: return KEY_TAB;
            case 0x0D: return KEY_ENTER;
            case 0x10:
            case 0xA0: return KEY_LEFTSHIFT;
            case 0xA1: return KEY_RIGHTSHIFT;
            case 0x11:
            case 0xA2: return KEY_LEFTCTRL;
            case 0xA3: return KEY_RIGHTCTRL;
            case 0x12:
            case 0xA4: return KEY_LEFTALT;
            case 0xA5: return KEY_RIGHTALT;
            case 0x14: return KEY_CAPSLOCK;
            case 0x1B: return KEY_ESC;
            case 0x20: return KEY_SPACE;
            case 0x21: return KEY_PAGEUP;
            case 0x22: return KEY_PAGEDOWN;
            case 0x23: return KEY_END;
            case 0x24: return KEY_HOME;
            case 0x25: return KEY_LEFT;
            case 0x26: return KEY_UP;
            case 0x27: return KEY_RIGHT;
            case 0x28: return KEY_DOWN;
            case 0x2D: return KEY_INSERT;
            case 0x2E: return KEY_DELETE;
            case 0x30: return KEY_0;
            case 0x31: return KEY_1;
            case 0x32: return KEY_2;
            case 0x33: return KEY_3;
            case 0x34: return KEY_4;
            case 0x35: return KEY_5;
            case 0x36: return KEY_6;
            case 0x37: return KEY_7;
            case 0x38: return KEY_8;
            case 0x39: return KEY_9;
            case 0x41: return KEY_A; case 0x42: return KEY_B; case 0x43: return KEY_C;
            case 0x44: return KEY_D; case 0x45: return KEY_E; case 0x46: return KEY_F;
            case 0x47: return KEY_G; case 0x48: return KEY_H; case 0x49: return KEY_I;
            case 0x4A: return KEY_J; case 0x4B: return KEY_K; case 0x4C: return KEY_L;
            case 0x4D: return KEY_M; case 0x4E: return KEY_N; case 0x4F: return KEY_O;
            case 0x50: return KEY_P; case 0x51: return KEY_Q; case 0x52: return KEY_R;
            case 0x53: return KEY_S; case 0x54: return KEY_T; case 0x55: return KEY_U;
            case 0x56: return KEY_V; case 0x57: return KEY_W; case 0x58: return KEY_X;
            case 0x59: return KEY_Y; case 0x5A: return KEY_Z;
            case 0x5B: return KEY_LEFTMETA;
            case 0x5C: return KEY_RIGHTMETA;
            case 0x70: return KEY_F1; case 0x71: return KEY_F2; case 0x72: return KEY_F3;
            case 0x73: return KEY_F4; case 0x74: return KEY_F5; case 0x75: return KEY_F6;
            case 0x76: return KEY_F7; case 0x77: return KEY_F8; case 0x78: return KEY_F9;
            case 0x79: return KEY_F10; case 0x7A: return KEY_F11; case 0x7B: return KEY_F12;
            case 0xBA: return KEY_SEMICOLON;
            case 0xBB: return KEY_EQUAL;
            case 0xBC: return KEY_COMMA;
            case 0xBD: return KEY_MINUS;
            case 0xBE: return KEY_DOT;
            case 0xBF: return KEY_SLASH;
            case 0xC0: return KEY_GRAVE;
            case 0xDB: return KEY_LEFTBRACE;
            case 0xDC: return KEY_BACKSLASH;
            case 0xDD: return KEY_RIGHTBRACE;
            case 0xDE: return KEY_APOSTROPHE;
            default: return 0;
        }
    }
};
