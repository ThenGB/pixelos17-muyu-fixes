typedef unsigned char uint8_t;
typedef unsigned short uint16_t;
typedef unsigned int uint32_t;
typedef unsigned long size_t;

extern "C" {
void *dlsym(void *handle, const char *symbol);
void free(void *ptr);
int getpid(void);
long syscall(long number, ...);
}

#define RTLD_DEFAULT ((void *)0)
#define RTLD_NEXT ((void *)-1L)
#define SYS_gettid 178

static volatile uint32_t g_pending_src = 0;
static volatile uint32_t g_pending_dst = 0;

struct xcb_client_message_event_t {
    uint8_t response_type;
    uint8_t format;
    uint16_t sequence;
    uint32_t window;
    uint32_t type;
    uint32_t data[5];
};

struct xcb_intern_atom_reply_t {
    uint8_t response_type;
    uint8_t pad0;
    uint16_t sequence;
    uint32_t length;
    uint32_t atom;
};

struct QListData {
    int ref;
    int alloc;
    int begin;
    int end;
    void *array[1];
};

struct QList {
    QListData *d;
    QList() : d(nullptr) {}
    QList(const QList &) = delete;
    ~QList() {
        if (d && d->ref != -1 && __atomic_sub_fetch(&d->ref, 1, __ATOMIC_ACQ_REL) == 0) {
            typedef void (*dispose_fn)(QListData *);
            static dispose_fn fn = (dispose_fn)dlsym(RTLD_DEFAULT, "_ZN6kso_qt9QListData7disposeEPNS0_4DataE");
            if (fn) fn(d);
        }
    }
};

static uint32_t get_merge_atom(void *conn) {
    static void *last_conn = nullptr;
    static uint32_t atom = 0;
    if (conn == last_conn && atom != 0) return atom;
    typedef uint32_t (*intern_fn)(void *, uint8_t, uint16_t, const char *);
    typedef xcb_intern_atom_reply_t *(*reply_fn)(void *, uint32_t, void *);
    static intern_fn fn_intern = (intern_fn)dlsym(RTLD_NEXT, "xcb_intern_atom");
    static reply_fn fn_reply = (reply_fn)dlsym(RTLD_NEXT, "xcb_intern_atom_reply");
    if (!fn_intern || !fn_reply) return 0;
    uint32_t cookie = fn_intern(conn, 0, 15, "_MUYU_MERGE_TAB");
    xcb_intern_atom_reply_t *rep = fn_reply(conn, cookie, nullptr);
    if (rep) {
        atom = rep->atom;
        last_conn = conn;
        free(rep);
    }
    return atom;
}

static void *find_mw_by_xid(uint32_t xid) {
    typedef QList (*tlw_fn)();
    typedef unsigned long (*winid_fn)(void *);
    typedef void *(*cast_fn)(void *, void *);
    static tlw_fn fn_tlw = (tlw_fn)dlsym(RTLD_DEFAULT, "_ZN6kso_qt12QApplication15topLevelWidgetsEv");
    static winid_fn fn_winid = (winid_fn)dlsym(RTLD_DEFAULT, "_ZNK6kso_qt7QWidget5winIdEv");
    static cast_fn fn_cast = (cast_fn)dlsym(RTLD_DEFAULT, "_ZNK6kso_qt11QMetaObject4castEPNS_7QObjectE");
    static void *meta_obj = dlsym(RTLD_DEFAULT, "_ZN16KPromeMainWindow16staticMetaObjectE");
    if (!fn_tlw || !fn_winid || !fn_cast || !meta_obj || xid == 0) return nullptr;
    QList list = fn_tlw();
    if (!list.d) return nullptr;
    for (int i = list.d->begin; i < list.d->end; ++i) {
        void *w = list.d->array[i];
        if (!w || !fn_cast(meta_obj, w)) continue;
        if (fn_winid(w) == (unsigned long)xid) return w;
    }
    return nullptr;
}

static void handle_merge(uint32_t src_xid, uint32_t dst_xid) {
    typedef bool (*can_merge_fn)(void *);
    typedef void (*on_merge_fn)(void *);
    static can_merge_fn fn_can = (can_merge_fn)dlsym(RTLD_DEFAULT, "_ZN16KPromeMainWindow23canMergeIntoOtherWindowEv");
    static on_merge_fn fn_merge = (on_merge_fn)dlsym(RTLD_DEFAULT, "_ZN16KPromeMainWindow17onMergeBtnClickedEv");
    if (!fn_merge) return;

    // Trigger merge on the TARGET (dst) window first so WPS pulls the dragged tab directly
    // into dst and closes src, keeping dst at its exact position and size with zero jump.
    if (dst_xid != 0 && dst_xid != src_xid) {
        void *dst_mw = find_mw_by_xid(dst_xid);
        if (dst_mw && (!fn_can || fn_can(dst_mw))) {
            fn_merge(dst_mw);
        }
    }
    // Fallback: if WPS ignored onMergeBtnClicked() on dst (e.g. primary/home window) and
    // both windows still exist, trigger merge on src_xid instead.
    if (find_mw_by_xid(src_xid) != nullptr && (dst_xid == 0 || find_mw_by_xid(dst_xid) != nullptr)) {
        void *src_mw = find_mw_by_xid(src_xid);
        if (src_mw && (!fn_can || fn_can(src_mw))) {
            fn_merge(src_mw);
        }
    }
}

static void maybe_dispatch_pending() {
    uint32_t sx = __atomic_load_n(&g_pending_src, __ATOMIC_ACQUIRE);
    if (sx == 0) return;
    if ((long)getpid() != syscall(SYS_gettid)) return;
    if (__atomic_exchange_n(&g_pending_src, 0, __ATOMIC_ACQ_REL) == sx) {
        uint32_t dx = __atomic_exchange_n(&g_pending_dst, 0, __ATOMIC_ACQ_REL);
        handle_merge(sx, dx);
    }
}

extern "C" __attribute__((visibility("default")))
int poll(void *fds, unsigned long nfds, int timeout) {
    typedef int (*orig_fn)(void *, unsigned long, int);
    static orig_fn orig = (orig_fn)dlsym(RTLD_NEXT, "poll");
    maybe_dispatch_pending();
    int r = orig ? orig(fds, nfds, timeout) : -1;
    maybe_dispatch_pending();
    return r;
}

extern "C" __attribute__((visibility("default")))
int ppoll(void *fds, unsigned long nfds, const void *tmo, const void *sigmask) {
    typedef int (*orig_fn)(void *, unsigned long, const void *, const void *);
    static orig_fn orig = (orig_fn)dlsym(RTLD_NEXT, "ppoll");
    maybe_dispatch_pending();
    int r = orig ? orig(fds, nfds, tmo, sigmask) : -1;
    maybe_dispatch_pending();
    return r;
}

extern "C" __attribute__((visibility("default")))
void *xcb_wait_for_event(void *conn) {
    typedef void *(*orig_fn)(void *);
    static orig_fn orig = (orig_fn)dlsym(RTLD_NEXT, "xcb_wait_for_event");
    if (!orig) return nullptr;
    while (true) {
        xcb_client_message_event_t *ev = (xcb_client_message_event_t *)orig(conn);
        if (!ev) return nullptr;
        if ((ev->response_type & 0x7f) == 33) {
            uint32_t ma = get_merge_atom(conn);
            if (ma != 0 && ev->type == ma) {
                __atomic_store_n(&g_pending_dst, ev->data[0], __ATOMIC_RELEASE);
                __atomic_store_n(&g_pending_src, ev->window, __ATOMIC_RELEASE);
                return ev;
            }
        }
        return ev;
    }
}
