// A small Mac for Linux: the C functions, classes and selectors that `macin` uses, with one keyboard, one
// pasteboard and a few apps. run.py builds macin.main against it, so that its threads, its event tap, its
// promises and its limits really run. It keeps macOS's rules where they are known (main thread, who owns
// what, a tap without permission holds up every key) and says "mac ERROR" when one is broken.
// It proves nothing about macOS itself.
//
// Orders come as lines from the FIFO $FAKE_MAC; what happens goes to standard output as "mac ...".
#define _GNU_SOURCE
#include "names.h" // `#define CFRelease fake_CFRelease` and so on: Blood has stubs of its own for some of them
#include <fcntl.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#pragma GCC diagnostic ignored "-Wmisleading-indentation"
typedef struct obj O;
typedef struct cls { uint64_t magic; const char *name; struct cls *parent; struct { const char *sel; void *imp; } m[8]; int n; } Cls;
typedef struct { char *name; char *data; size_t n; O *provider; } Rep;
enum { STR = 1, DATA, ARRAY, DICT, ITEM, BOARD, WORKSPACE, CENTER, APP, URL, NUMBER, EVENT, KEYSOURCE, LOOPSOURCE, PORT, LOOP, ELEMENT, LAYOUT, NSAPP, WINDOW, HOW, CUSTOM, BOOLEAN, NOTE, KINDS };
static const char *KIND[KINDS] = {"", "string", "data", "array", "dictionary", "item", "", "", "", "", "url", "number", "event", "keysource", "loopsource", "port", "loop", "element", "layout", "", "", "how", "custom", "boolean", "note"};
struct obj {
  uint64_t magic; int kind, rc; Cls *isa;
  char *s; size_t n;            // STR, DATA
  O *list[64]; int count;       // ARRAY; DICT: key, value, key, value
  Rep rep[16]; int reps;        // ITEM
  int64_t num; uint64_t flags; int64_t user; int key; bool down, repeat; int from; uint16_t text[32]; int texts; // EVENT, NUMBER, ELEMENT (pid)
  bool on, valid, signaled; struct msg *first; O *port; O *loop; uint32_t notify; void *call; uint64_t info; // PORT, LOOPSOURCE
  pthread_t owner; bool stop, main; uint64_t extra[2];
};
typedef struct msg { struct msg *next; uint32_t type; O *event; bool done; uint64_t answer; bool late; } Msg;
#define LIVE 0x4C49564531ull
#define DEAD 0xDEADDEADull
#define CLASS 0x434C415353ull

static pthread_mutex_t G = PTHREAD_RECURSIVE_MUTEX_INITIALIZER_NP;
static pthread_cond_t C;
static int live[KINDS];
static __thread O *pool[4096]; static __thread int pooled, pools; static __thread O *my_loop;

static void say(const char *f, ...) {
  char b[70000]; va_list a; va_start(a, f); int n = snprintf(b, 5, "mac "); n += vsnprintf(b + n, sizeof b - n - 2, f, a); va_end(a);
  if (n > (int)sizeof b - 2) n = sizeof b - 2;
  b[n++] = '\n'; if (write(1, b, n) < 0) {}
}
#define ERROR(...) ({ char e_[400]; snprintf(e_, sizeof e_, __VA_ARGS__); say("ERROR %s", e_); })
static uint64_t now(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return t.tv_sec * 1000000000ull + t.tv_nsec; }
static void ms(int n) { usleep(n * 1000); }
static bool on_main(void) { return syscall(SYS_gettid) == getpid(); }
static void main_only(const char *what) { if (!on_main()) ERROR("%s on a thread that is not the main one", what); }

static O *make(int kind) { O *o = calloc(1, sizeof *o); o->magic = LIVE; o->kind = kind; o->rc = 1; pthread_mutex_lock(&G); live[kind]++; pthread_mutex_unlock(&G); return o; }
static O *check(O *o, const char *what) { if (!o || o->magic != LIVE) { ERROR("%s: %s", what, !o ? "nil" : o->magic == DEAD ? "used after its release" : "not an object"); _exit(70); } return o; }
static O *keep(O *o) { check(o, "retain"); __atomic_add_fetch(&o->rc, 1, __ATOMIC_SEQ_CST); return o; }
static void drop(O *o) {
  check(o, "release");
  if (__atomic_sub_fetch(&o->rc, 1, __ATOMIC_SEQ_CST)) return;
  pthread_mutex_lock(&G); live[o->kind]--; pthread_mutex_unlock(&G);
  for (int i = 0; i < o->count; i++) drop(o->list[i]);
  if (o->port) drop(o->port);
  o->magic = DEAD; // never freed: whoever still uses it is found out
}
static O *later(O *o) { if (!pools) { ERROR("a %s is autoreleased without a pool", KIND[o->kind]); return o; } pool[pooled++] = o; return o; }
uint64_t objc_autoreleasePoolPush(void) { pools++; return pooled + 1; }
void objc_autoreleasePoolPop(uint64_t at) { pools--; while (pooled > (int)at - 1) drop(pool[--pooled]); }
void objc_release(O *o) { drop(o); }
O *CFRetain(O *o) { return keep(o); }
void CFRelease(O *o) { drop(o); }

static O *text_n(const char *s, size_t n) { O *o = make(STR); o->s = malloc(n + 1); memcpy(o->s, s, n); o->s[n] = 0; o->n = n; return o; }
static O *text(const char *s) { return text_n(s, strlen(s)); }
static O *number(int64_t v) { O *o = make(NUMBER); o->num = v; return o; }

// --- the world
typedef struct { int pid; char id[64], path[128]; bool hidden, ended, act, ax, open, hangs; char role[32]; bool editable; int read_ms; } App;
static App apps[16]; static int n_apps; static int front_pid, next_front;
static bool trusted = true, tap_ok = true, active, popup; static int version_a = 26, version_b = 1; static char allowed_ids[256] = "*";
static int access_rule = 2, secure_pid; static char layout[16] = "us"; static bool input_method; static int slow_ms;
static uint64_t hid_flags, session_flags; static bool session_key[256]; static int busy_ms;
static int64_t board_count = 1; static O *board_items; static bool tool_reads; static bool no_write;
static O *BOARD_, *WORK, *CENTER_, *NSAPP_, *WINDOW_, *YES_, *MAINLOOP;
static struct { O *who; const char *sel; } observers[8]; static int n_observers;
static struct { void (*f)(uint64_t); uint64_t x; } queue[256]; static unsigned q_in, q_out;
static O *notify_ports[32]; static uint32_t n_notify;
static O *taps[32]; static int n_taps;
static App *app_of(int pid) { for (int i = 0; i < n_apps; i++) if (apps[i].pid == pid && !apps[i].ended) return &apps[i]; return 0; }

// --- exported variables
static O *var[32]; static const char *VARS[] = {"kCFRunLoopDefaultMode", "NSWorkspaceApplicationKey", "NSWorkspaceDidActivateApplicationNotification", "kTISPropertyUnicodeKeyLayoutData", "kTISPropertyInputSourceType", "kTISTypeKeyboardLayout", "kCFBooleanTrue"};
void *dlsym(int64_t h, const char *name) {
  if (h != -2) ERROR("dlsym handle");
  for (unsigned i = 0; i < sizeof VARS / sizeof *VARS; i++) if (!strcmp(VARS[i], name)) return &var[i];
  ERROR("no variable %s", name); return 0;
}
int sysctlbyname(const char *n, char *old, size_t *len, void *a, size_t b) { (void)a; (void)b; if (strcmp(n, "kern.osproductversion")) return -1; *len = snprintf(old, *len, "%d.%d", version_a, version_b) + 1; return 0; }
int pthread_main_np(void) { return on_main(); }
int pthread_set_qos_class_self_np(uint32_t c, int r) { (void)r; if (c != 0x21) ERROR("qos"); return 0; }

// --- run loops
static O *loop_here(void) { if (!my_loop) { my_loop = make(LOOP); my_loop->owner = pthread_self(); my_loop->main = on_main(); if (my_loop->main) MAINLOOP = my_loop; } return my_loop; }
O *CFRunLoopGetCurrent(void) { return loop_here(); }
static void poke(void) { pthread_mutex_lock(&G); pthread_cond_broadcast(&C); pthread_mutex_unlock(&G); }
void CFRunLoopWakeUp(O *l) { check(l, "CFRunLoopWakeUp"); poke(); }
void CFRunLoopStop(O *l) { check(l, "CFRunLoopStop")->stop = true; poke(); }
struct SourceContext { int64_t version; uint64_t info, unused[7]; void (*perform)(uint64_t); };
O *CFRunLoopSourceCreate(uint64_t a, int64_t order, struct SourceContext *c) { (void)a; (void)order; if (c->version) ERROR("context version"); O *o = make(LOOPSOURCE); o->call = c->perform; o->info = c->info; return o; }
void CFRunLoopSourceSignal(O *s) { check(s, "CFRunLoopSourceSignal")->signaled = true; }
static O *sources[64]; static int n_sources;
void CFRunLoopAddSource(O *l, O *s, O *mode) { if (mode != var[0]) ERROR("mode"); pthread_mutex_lock(&G); check(s, "add source")->loop = l; keep(s); sources[n_sources++] = s; pthread_cond_broadcast(&C); pthread_mutex_unlock(&G); }
void CFRunLoopRemoveSource(O *l, O *s, O *mode) {
  if (mode != var[0]) ERROR("mode"); pthread_mutex_lock(&G);
  for (int i = 0; i < n_sources; i++) if (sources[i] == s && s->loop == l) { sources[i] = sources[--n_sources]; s->loop = 0; drop(s); break; }
  pthread_mutex_unlock(&G);
}
static void tell_front(int pid);
int32_t CFRunLoopRunInMode(O *mode, double seconds, bool once) {
  if (mode != var[0]) ERROR("mode");
  O *me = loop_here(); uint64_t end = now() + (uint64_t)(seconds * 1e9); int r = 0; bool first = true;
  pthread_mutex_lock(&G);
  while (!r) {
    int mine = 0; O *s = 0;
    for (int i = 0; i < n_sources; i++) if (sources[i]->loop == me) { mine++; if (!s && (sources[i]->signaled || (sources[i]->port && sources[i]->port->first))) s = sources[i]; }
    if (me->stop) { me->stop = false; r = 2; }
    else if (me->main && busy_ms) { int n = busy_ms; busy_ms = 0; pthread_mutex_unlock(&G); ms(n); pthread_mutex_lock(&G); }
    else if (s) {
      keep(s); O *p = s->port; Msg *m = 0;
      if (p) { m = p->first; p->first = m->next; } else s->signaled = false;
      pthread_mutex_unlock(&G);
      if (!p) ((void (*)(uint64_t))s->call)(s->info);
      else if (p->notify) { ((void (*)(O *, void *, int64_t, uint64_t))p->call)(p, 0, 0, p->info); free(m); }
      else { uint64_t a = ((uint64_t (*)(uint64_t, uint32_t, O *, uint64_t))p->call)(0, m->type, m->event, p->info); pthread_mutex_lock(&G); m->answer = a; m->done = true; if (m->late) free(m); pthread_cond_broadcast(&C); pthread_mutex_unlock(&G); }
      drop(s); pthread_mutex_lock(&G);
      if (once) r = 4;
    }
    else if (me->main && q_out != q_in) { unsigned i = q_out++ % 256; void (*f)(uint64_t) = queue[i].f; uint64_t x = queue[i].x; pthread_mutex_unlock(&G); f(x); pthread_mutex_lock(&G); }
    else if (me->main && next_front) { int pid = next_front; next_front = 0; pthread_mutex_unlock(&G); tell_front(pid); pthread_mutex_lock(&G); }
    else if (!mine && !me->main) r = 1;
    else if (now() >= end && !first) r = 3;
    else { first = false; struct timespec t = {end / 1000000000, end % 1000000000}; pthread_cond_timedwait(&C, &G, &t); }
  }
  pthread_mutex_unlock(&G); return r;
}
char _dispatch_main_q;
void dispatch_async_f(void *q, uint64_t x, void (*f)(uint64_t)) { if (q != &_dispatch_main_q) ERROR("queue"); pthread_mutex_lock(&G); queue[q_in++ % 256] = (typeof(queue[0])){f, x}; pthread_cond_broadcast(&C); pthread_mutex_unlock(&G); }

// --- ports, taps, privacy news
O *CFMachPortCreateRunLoopSource(uint64_t a, O *port, int64_t order) { (void)a; (void)order; O *o = make(LOOPSOURCE); o->port = keep(port); return o; }
static void remove_tap(O *p) { for (int i = 0; i < n_taps; i++) if (taps[i] == p) { memmove(taps + i, taps + i + 1, (--n_taps - i) * sizeof *taps); return; } }
void CFMachPortInvalidate(O *p) { check(p, "invalidate"); pthread_mutex_lock(&G); p->valid = p->on = false; remove_tap(p); pthread_mutex_unlock(&G); }
struct PortContext { int64_t version; uint64_t info, unused[3]; };
O *CFMachPortCreateWithPort(uint64_t a, uint32_t port, void *call, struct PortContext *c, void *f) { (void)a; (void)f; if (!port || port >= 32) { ERROR("mach port"); return 0; } O *o = make(PORT); o->valid = true; o->notify = port; o->call = call; o->info = c->info; notify_ports[port] = o; return o; }
uint32_t notify_register_mach_port(const char *name, uint32_t *port, int flags, int *token) { if (flags || strcmp(name, "com.apple.tcc.access.changed")) ERROR("notify"); *port = ++n_notify; *token = n_notify; say("listens for privacy"); return 0; }
uint32_t notify_cancel(int token) { notify_ports[token] = 0; return 0; }
O *CGEventTapCreate(uint32_t place, uint32_t at, uint32_t options, uint64_t mask, void *f, uint64_t user) {
  if (place != 1 || options) ERROR("tap options");
  if (!trusted) { ERROR("a tap was asked for without the permission: macOS may show a dialog"); return 0; }
  if (!tap_ok) return 0;
  O *o = make(PORT); o->valid = o->on = true; o->call = f; o->info = user; o->flags = mask;
  if (mask != 1) { if (mask != 0x1C00) ERROR("mask"); say("tap made"); pthread_mutex_lock(&G); if (at == 0) { memmove(taps + 1, taps, n_taps++ * sizeof *taps); taps[0] = o; } else taps[n_taps++] = o; pthread_mutex_unlock(&G); }
  return o;
}
void CGEventTapEnable(O *t, bool on) { check(t, "CGEventTapEnable")->on = on; if (!on) say("tap off"); }
bool CGEventTapIsEnabled(O *t) { return check(t, "CGEventTapIsEnabled")->on; }
bool AXIsProcessTrusted(void) { return trusted; }
bool AXIsProcessTrustedWithOptions(O *d) { check(d, "options"); O *v = d->list[1]; return trusted && (!strcmp(allowed_ids, "*") || (strcmp(v->s, "*") && strstr(allowed_ids, v->s))); }
O *CGSessionCopyCurrentDictionary(void) { O *d = make(DICT); d->list[0] = text("kCGSSessionSecureInputPID"); d->list[1] = number(secure_pid); d->count = 2; return d; }
bool IsSecureEventInputEnabled(void) { main_only("IsSecureEventInputEnabled"); return secure_pid != 0; }

// --- events
uint64_t CGEventGetFlags(O *e) { return check(e, "event")->flags; }
void CGEventSetFlags(O *e, uint64_t f) { check(e, "event")->flags = f; }
int64_t CGEventGetIntegerValueField(O *e, uint32_t f) { check(e, "event"); return f == 8 ? e->repeat : f == 9 ? e->key : f == 41 ? e->from : f == 42 ? e->user : (ERROR("field %u", f), 0); }
void CGEventSetIntegerValueField(O *e, uint32_t f, int64_t v) { if (f != 42) ERROR("field"); check(e, "event")->user = v; }
O *CGEventSourceCreate(int s) { if (s != -1) ERROR("source state"); return make(KEYSOURCE); }
void CGEventSourceSetLocalEventsSuppressionInterval(O *s, double t) { check(s, "source"); if (t != 0) ERROR("interval"); }
uint64_t CGEventSourceFlagsState(int s) { return s == 1 ? hid_flags : session_flags; }
bool CGEventSourceKeyState(int s, uint16_t k) { (void)s; return session_key[k & 255]; }
O *CGEventCreateKeyboardEvent(O *s, uint16_t k, bool down) { check(s, "source"); O *e = make(EVENT); e->key = k; e->down = down; e->from = getpid(); return e; }
void CGEventKeyboardSetUnicodeString(O *e, uint64_t n, uint16_t *u) { if (n > 20) ERROR("%lu units in one event", (unsigned long)n); memcpy(check(e, "event")->text, u, 2 * (n > 32 ? 32 : n)); e->texts = n; }

static O *plain_of(O *item, int depth);
static char *read_board(void) { // what another app gets when it pastes; asks for promises
  pthread_mutex_lock(&G); O *it = board_items && board_items->count ? keep(board_items->list[0]) : 0; pthread_mutex_unlock(&G);
  if (!it) return strdup("(nothing)");
  O *t = plain_of(it, 0); drop(it);
  char *s = t ? strdup(t->s) : strdup("(no text)"); if (t) drop(t); return s;
}
static void *pastes(void *x) { App a = *(App *)x; free(x); if (a.read_ms) ms(a.read_ms); char *s = read_board(); say("app %d pasted %s", a.pid, s); free(s); return 0; }
static int v_key(void) { return !strcmp(layout, "dvorak") ? 47 : 9; }
static void arrives(O *e) { // at the app in front
  App *a = app_of(front_pid);
  if (e->from && e->user != 0x4F545053 && e->down) say("app %d gets key %d", front_pid, e->key);
  else if (!e->from && e->num != 12) say("app %d gets key %d %s", front_pid, e->key, e->down ? "down" : "up");
  if (a && e->down && e->key == v_key() && e->flags & 0x100000 && a->read_ms >= 0) { App *c = malloc(sizeof *c); *c = *a; pthread_t t; pthread_create(&t, 0, pastes, c); pthread_detach(t); }
}
static void send_event(O *e, uint32_t type) {
  pthread_mutex_lock(&G);
  for (int i = 0; i < n_taps; i++) {
    O *t = taps[i]; if (!t->on) continue;
    keep(t);
    if (!trusted) ERROR("the Mac is frozen: a tap is on without the permission");
    Msg *m = calloc(1, sizeof *m); m->type = type; m->event = e;
    Msg **p = &t->first; while (*p) p = &(*p)->next; *p = m;
    pthread_cond_broadcast(&C);
    uint64_t end = now() + 1000000000; struct timespec at = {end / 1000000000, end % 1000000000};
    while (!m->done && now() < end) pthread_cond_timedwait(&C, &G, &at);
    if (!m->done) { t->on = false; m->late = true; say("tap too slow, switched off"); drop(t); break; }
    uint64_t r = m->answer; free(m); drop(t);
    if (!r) { pthread_mutex_unlock(&G); return; }
  }
  if (!e->from && type != 12) session_key[e->key & 255] = e->down; // a swallowed key never gets here
  pthread_mutex_unlock(&G);
  arrives(e);
}
void CGEventPost(uint32_t place, O *e) {
  if (place != 1) ERROR("place"); check(e, "event");
  if (e->down && e->key == 0x37) say("cmd down"); if (!e->down && e->key == 0x37) say("cmd up");
  send_event(e, e->key == 0x37 ? 12 : e->down ? 10 : 11);
}
void CGEventPostToPid(int pid, O *e) { check(e, "event"); if (!e->down) return; char b[200]; int n = 0; for (int i = 0; i < e->texts; i++) { uint32_t c = e->text[i]; if (c >= 0xD800 && c < 0xDC00 && i + 1 < e->texts) { c = 0x10000 + ((c - 0xD800) << 10) + (e->text[++i] - 0xDC00); b[n++] = 0xF0 | c >> 18; b[n++] = 0x80 | (c >> 12 & 63); b[n++] = 0x80 | (c >> 6 & 63); b[n++] = 0x80 | (c & 63); } else if (c < 128) b[n++] = c; else if (c < 2048) { b[n++] = 0xC0 | c >> 6; b[n++] = 0x80 | (c & 63); } else { b[n++] = 0xE0 | c >> 12; b[n++] = 0x80 | (c >> 6 & 63); b[n++] = 0x80 | (c & 63); } } b[n] = 0; say("app %d typed %s", pid, b); }

// --- CoreFoundation
uint64_t CFGetTypeID(O *o) { return check(o, "type")->kind; }
uint64_t CFStringGetTypeID(void) { return STR; }
uint64_t CFBooleanGetTypeID(void) { return BOOLEAN; }
uint64_t AXUIElementGetTypeID(void) { return ELEMENT; }
bool CFBooleanGetValue(O *o) { return o->num; }
bool CFEqual(O *a, O *b) { return a == b || (a->kind == STR && b->kind == STR && !strcmp(a->s, b->s)); }
char *CFDataGetBytePtr(O *o) { return check(o, "data")->s; }

// --- keyboard layouts
static O *lay(const char *name, bool method) { O *o = make(LAYOUT); o->s = strdup(name); o->num = method; o->count = 2; o->list[0] = make(DATA); o->list[0]->s = o->s; o->list[1] = text(method ? "TISTypeKeyboardInputMode" : "TISTypeKeyboardLayout"); return o; }
O *TISCopyCurrentKeyboardLayoutInputSource(void) { main_only("TIS"); return lay(layout, false); }
O *TISCopyCurrentASCIICapableKeyboardLayoutInputSource(void) { main_only("TIS"); return lay(strcmp(layout, "russian") ? layout : "us", false); }
O *TISCopyCurrentKeyboardInputSource(void) { main_only("TIS"); return lay(layout, input_method); }
O *TISGetInputSourceProperty(O *s, O *k) { main_only("TIS"); return k == var[3] ? check(s, "layout")->list[0] : k == var[4] ? s->list[1] : (ERROR("property"), (O *)0); }
uint8_t LMGetKbdType(void) { return 40; }
int UCKeyTranslate(const char *l, uint16_t k, uint16_t action, uint32_t mods, uint32_t kind, uint32_t options, uint32_t *dead, uint64_t max, uint64_t *n, uint16_t *out) {
  static const char US[] = "asdfhgzxcv\0bqweryt123465=97-80]ou[ip\0lj'k;\\,/nm.\0 `", DV[] = "aoeuidhtq;\0jx',.pfyghcrl"; (void)dead;
  if (action != 3 || kind != 40 || options != 1 || max != 4) ERROR("UCKeyTranslate"); *n = 0;
  char c = k < sizeof US - 1 ? US[k] : 0;
  if (!strcmp(l, "dvorak")) { c = k == 47 ? 'v' : k == 9 ? 'k' : k < 9 ? DV[k] : 0; }
  if (!c) return 0;
  *n = 1; out[0] = !strcmp(l, "russian") && c >= 'a' && c <= 'z' ? 0x430 + c - 'a' : c; (void)mods; return 0;
}

// --- Accessibility
O *AXUIElementCreateApplication(int pid) { O *e = make(ELEMENT); e->num = pid; return e; }
int AXUIElementSetMessagingTimeout(O *e, float s) { check(e, "element")->on = s > 0.19f && s < 0.21f; return 0; }
static bool hangs(O *e) { App *a = app_of(e->num); if (!a || !a->hangs) return false; if (!e->on) ERROR("asked without a limit: six seconds"); ms(200); return true; }
int AXUIElementCopyAttributeValue(O *e, O *name, O **out) {
  if (on_main()) ERROR("Accessibility on the main thread"); check(e, "element"); App *a = app_of(e->num);
  if (hangs(e)) return -25204;
  if (!a) return -25202;
  if (!strcmp(name->s, "AXFocusedUIElement")) { if (!a->role[0]) return -25212; O *f = make(ELEMENT); f->num = a->pid; f->down = true; *out = f; return 0; }
  if (!strcmp(name->s, "AXRole")) { *out = text(e->down ? a->role : "AXApplication"); return 0; }
  if (!strcmp(name->s, "AXEditable")) { if (!a->editable) return -25205; *out = keep(YES_); return 0; }
  ERROR("attribute %s", name->s); return -25205;
}
static void go_front(int pid) { pthread_mutex_lock(&G); next_front = pid; pthread_cond_broadcast(&C); pthread_mutex_unlock(&G); }
int AXUIElementSetAttributeValue(O *e, O *name, O *v) { if (strcmp(name->s, "AXFrontmost") || v != YES_) ERROR("set"); if (hangs(e)) return -25204; App *a = app_of(e->num); say("AXFrontmost %d", (int)e->num); if (a && a->ax) go_front(a->pid); return 0; }

// --- classes and selectors
#define K(n) static Cls k_##n = {CLASS, #n, 0, {}, 0}; Cls *fake_class_##n(void) { return &k_##n; }
K(NSObject) K(NSString) K(NSData) K(NSMutableArray) K(NSDictionary) K(NSPasteboard) K(NSPasteboardItem) K(NSWorkspace) K(NSWorkspaceOpenConfiguration) K(NSRunningApplication) K(NSApplication)
static Cls *mine[8]; static int n_mine;
Cls *objc_getClass(const char *n) { for (int i = 0; i < n_mine; i++) if (!strcmp(mine[i]->name, n)) return mine[i]; return 0; }
void *objc_getProtocol(const char *n) { return strcmp(n, "NSPasteboardItemDataProvider") ? 0 : &k_NSObject; }
Cls *objc_allocateClassPair(Cls *p, const char *n, size_t x) { if (p != &k_NSObject || x) ERROR("class"); Cls *c = calloc(1, sizeof *c); c->magic = CLASS; c->name = strdup(n); c->parent = p; return c; }
void objc_registerClassPair(Cls *c) { mine[n_mine++] = c; }
bool class_addMethod(Cls *c, const char *sel, void *imp, const char *types) { int colons = 0; for (const char *p = sel; *p; p++) colons += *p == ':'; if ((int)strlen(types) != colons + 3) ERROR("types of %s", sel); c->m[c->n].sel = sel; c->m[c->n++].imp = imp; return true; }
bool class_addProtocol(Cls *c, void *p) { (void)c; (void)p; return true; }
O *class_createInstance(Cls *c, size_t x) { if (x != 8) ERROR("extra"); O *o = make(CUSTOM); o->isa = c; return o; }
void *object_getIndexedIvars(O *o) { return check(o, "ivars")->extra; }
const char *sel_registerName(const char *n) { return strdup(n); }
static void *imp_of(O *o, const char *sel) { for (int i = 0; i < o->isa->n; i++) if (!strcmp(o->isa->m[i].sel, sel)) return o->isa->m[i].imp; ERROR("no method %s", sel); _exit(70); }

typedef const char *S;
static O *m_alloc(Cls *c, S s) { (void)s; if (c != &k_NSString) ERROR("alloc"); return make(STR); }
static O *m_new(Cls *c, S s) { (void)s; if (c == &k_NSPasteboardItem) return make(ITEM); if (c == &k_NSString) return text(""); ERROR("new"); return 0; }
static O *m_autorelease(O *o, S s) { (void)s; return later(o); }
static O *m_init(O *o, S s, const char *b, size_t n, uint64_t enc) { (void)s; if (enc != 4) ERROR("encoding"); o->s = malloc(n + 1); memcpy(o->s, b, n); o->s[n] = 0; o->n = n; return o; }
static char *m_utf8(O *o, S s) { (void)s; return o->s; }
static size_t m_len(O *o, S s) { (void)s; return o->n; }
static O *m_data(Cls *c, S s, const char *b, size_t n) { (void)c; (void)s; O *o = text_n(b, n); live[STR]--; live[DATA]++; o->kind = DATA; return later(o); }
static void m_get(O *o, S s, char *b, size_t n) { (void)s; memcpy(b, o->s, n); }
static O *m_array(Cls *c, S s) { (void)c; (void)s; return later(make(ARRAY)); }
static void m_add(O *a, S s, O *o) { (void)s; a->list[a->count++] = keep(o); }
static uint64_t m_count(O *a, S s) { (void)s; return a->count; }
static O *m_at(O *a, S s, uint64_t i) { (void)s; if (i >= (uint64_t)a->count) { ERROR("index"); _exit(70); } return a->list[i]; }
static O *m_dict(Cls *c, S s, O *v, O *k) { (void)c; (void)s; O *d = make(DICT); d->list[0] = keep(k); d->list[1] = keep(v); d->count = 2; return later(d); }
static O *m_entry(O *d, S s, O *k) { (void)s; for (int i = 0; i < d->count; i += 2) if (CFEqual(d->list[i], k)) return d->list[i + 1]; return 0; }
static int m_int(O *n, S s) { (void)s; return n->num; }

static O *m_general(Cls *c, S s) { (void)c; (void)s; return BOARD_; }
static int64_t m_changes(O *b, S s) { (void)b; (void)s; return board_count; }
static bool m_responds(O *b, S s, S which) { (void)b; (void)s; if (strcmp(which, "accessBehavior")) ERROR("responds"); return version_a > 15 || (version_a == 15 && version_b >= 4); }
static int64_t m_access(O *b, S s) { (void)b; (void)s; return access_rule; }
static O *m_items(O *b, S s) { (void)b; (void)s; if (on_main()) ERROR("a backup on the main thread"); if (access_rule == 1 || access_rule == 3) ERROR("macOS shows a dialog: may OpenTalk paste?"); pthread_mutex_lock(&G); O *l = later(keep(board_items)); pthread_mutex_unlock(&G); return l; }
static O *m_types(O *i, S s) { (void)s; O *a = later(make(ARRAY)); pthread_mutex_lock(&G); for (int k = 0; k < i->reps; k++) a->list[a->count++] = text(i->rep[k].name); pthread_mutex_unlock(&G); return a; }
static Rep *rep_of(O *i, const char *t) { for (int k = 0; k < i->reps; k++) if (!strcmp(i->rep[k].name, t)) return &i->rep[k]; return 0; }
static Rep *rep_new(O *i, const char *t) { Rep *r = rep_of(i, t); if (!r) { r = &i->rep[i->reps++]; r->name = strdup(t); } return r; }
struct ask { O *item; char *type; volatile bool done; };
static void ask_provider(uint64_t x) {
  struct ask *a = (void *)x; Rep *r = rep_of(a->item, a->type);
  if (r && !r->data) { O *t = text(a->type); if (r->provider->magic != LIVE) ERROR("the promise was read after its provider was released"); else ((void (*)(O *, S, O *, O *, O *))imp_of(r->provider, "pasteboard:item:provideDataForType:"))(r->provider, "pasteboard:item:provideDataForType:", BOARD_, a->item, t); drop(t); }
  pthread_mutex_lock(&G); a->done = true; pthread_cond_broadcast(&C); pthread_mutex_unlock(&G);
}
static O *bytes_of(O *item, const char *type) {
  Rep *r = rep_of(item, type); if (!r) return 0;
  if (!r->data && r->provider) { // the server asks the app that promised, on its main thread
    struct ask *a = calloc(1, sizeof *a); a->item = item; a->type = strdup(type);
    if (on_main()) ask_provider((uint64_t)a); else { dispatch_async_f(&_dispatch_main_q, (uint64_t)a, ask_provider); pthread_mutex_lock(&G); while (!a->done) pthread_cond_wait(&C, &G); pthread_mutex_unlock(&G); }
  }
  return r->data ? text_n(r->data, r->n) : 0;
}
static O *plain_of(O *item, int depth) { (void)depth; return bytes_of(item, "public.utf8-plain-text"); }
static O *m_datafor(O *i, S s, O *t) { (void)s; if (slow_ms) ms(slow_ms); O *d = bytes_of(i, t->s); return d ? later(d) : 0; }
static O *m_stringfor(O *b, S s, O *t) { (void)b; (void)s; if (access_rule == 1 || access_rule == 3) ERROR("macOS shows a dialog"); O *d = board_items->count ? bytes_of(board_items->list[0], t->s) : 0; return d ? later(d) : 0; }
static bool set_rep(O *i, const char *t, const char *b, size_t n) { pthread_mutex_lock(&G); Rep *r = rep_new(i, t); r->data = malloc(n + 1); memcpy(r->data, b, n); r->data[n] = 0; r->n = n; pthread_mutex_unlock(&G); return true; }
static bool m_setdata(O *i, S s, O *d, O *t) { (void)s; if (!strcmp(t->s, "public.file-url")) ERROR("a file url as bytes: other apps do not see it"); return set_rep(i, t->s, d->s, d->n); }
static bool m_setstring(O *i, S s, O *d, O *t) { (void)s; return set_rep(i, t->s, d->s, d->n); }
static bool m_setprovider(O *i, S s, O *p, O *types) { (void)s; for (int k = 0; k < types->count; k++) { Rep *r = rep_new(i, types->list[k]->s); r->data = 0; r->provider = p; } return true; }
static int64_t new_contents(void) { main_only("a new pasteboard"); pthread_mutex_lock(&G); drop(board_items); board_items = make(ARRAY); int64_t n = ++board_count; pthread_mutex_unlock(&G); return n; }
static int64_t m_clear(O *b, S s) { (void)b; (void)s; return new_contents(); }
static int64_t m_prepare(O *b, S s, uint64_t o) { (void)b; (void)s; if (o != 1) ERROR("options"); return new_contents(); }
static void show_board(const char *who) {
  char b[60000]; int n = 0; pthread_mutex_lock(&G); b[0] = 0;
  for (int i = 0; i < board_items->count; i++) { O *it = board_items->list[i]; n += snprintf(b + n, sizeof b - n, "%s", i ? "|" : ""); for (int k = 0; k < it->reps; k++) { Rep *r = &it->rep[k]; n += r->n > 100 ? snprintf(b + n, sizeof b - n, "%s%s=(%zu)", k ? ";" : "", r->name, r->n) : snprintf(b + n, sizeof b - n, "%s%s=%s", k ? ";" : "", r->name, r->data ? r->data : "(promise)"); } }
  pthread_mutex_unlock(&G); say("%s %s", who, b);
}
static void *tool(void *x) { (void)x; char *s = read_board(); say("tool read %s", s); free(s); return 0; }
static bool m_write(O *b, S s, O *l) { (void)b; (void)s; main_only("writeObjects"); if (no_write) return false; pthread_mutex_lock(&G); for (int i = 0; i < l->count; i++) board_items->list[board_items->count++] = keep(l->list[i]); pthread_mutex_unlock(&G); show_board("board"); if (tool_reads) { pthread_t t; pthread_create(&t, 0, tool, 0); pthread_detach(t); } return true; }

static O *m_workspace(Cls *c, S s) { (void)c; (void)s; return WORK; }
static O *m_center(O *w, S s) { (void)w; (void)s; return CENTER_; }
static void m_observe(O *c, S s, O *who, S sel, O *name, O *from) { (void)c; (void)s; if (name != var[2] || from) ERROR("observe"); observers[n_observers].who = who; observers[n_observers++].sel = sel; }
static void m_unobserve(O *c, S s, O *who) { (void)c; (void)s; for (int i = 0; i < n_observers; i++) if (observers[i].who == who) observers[i--] = observers[--n_observers]; }
static O *m_info(O *n, S s) { (void)s; return n->list[0]; }
static O *app_obj(int pid) { O *a = make(APP); a->num = pid; return a; }
static void tell_front(int pid) {
  front_pid = pid; active = pid == getpid(); objc_autoreleasePoolPush(); O *d = make(DICT), *n = make(NOTE); d->list[0] = keep(var[1]); d->list[1] = app_obj(pid); d->count = 2; n->list[0] = d; n->count = 1;
  for (int i = 0; i < n_observers; i++) { if (observers[i].who->magic != LIVE) { ERROR("news for an observer that is gone"); continue; } ((void (*)(O *, S, O *))imp_of(observers[i].who, observers[i].sel))(observers[i].who, observers[i].sel, n); }
  drop(n); objc_autoreleasePoolPop(1);
}
static O *m_front(O *w, S s) { (void)w; (void)s; return front_pid ? later(app_obj(front_pid)) : 0; }
static int m_pid(O *a, S s) { (void)s; return a->num; }
static O *some_text(const char *s) { return s[0] ? later(text(s)) : 0; }
static O *m_bundle(O *a, S s) { (void)s; App *x = app_of(a->num); return x ? some_text(x->id) : 0; }
static O *url(const char *p) { O *u = make(URL); u->s = strdup(p); return later(u); }
static O *m_bundleurl(O *a, S s) { (void)s; App *x = app_of(a->num); return x && x->id[0] ? url(x->path) : 0; }
static O *m_execurl(O *a, S s) { (void)s; App *x = app_of(a->num); return x ? url(x->path) : 0; }
static O *m_name(O *a, S s) { (void)s; App *x = app_of(a->num); if (!x) return 0; char *n = strdup(strrchr(x->path, '/') + 1), *d = strrchr(n, '.'); if (d) *d = 0; return some_text(n); }
static O *m_path(O *u, S s) { (void)s; return some_text(u->s); }
static O *m_withpid(Cls *c, S s, int pid) { (void)c; (void)s; return app_of(pid) ? later(app_obj(pid)) : 0; }
static bool m_activate(O *a, S s, uint64_t o) { (void)s; if (o) ERROR("options"); App *x = app_of(a->num); say("activate %d", (int)a->num); if (x && x->act) go_front(x->pid); return true; }
static bool m_ended(O *a, S s) { (void)s; return !app_of(a->num); }
static bool m_hidden(O *a, S s) { (void)s; App *x = app_of(a->num); return x && x->hidden; }
static bool m_unhide(O *a, S s) { (void)s; App *x = app_of(a->num); say("unhide %d", (int)a->num); if (x) x->hidden = false; return true; }
static O *m_how(Cls *c, S s) { (void)c; (void)s; return later(make(HOW)); }
static void m_howact(O *h, S s, bool on) { (void)s; h->on = on; }
static void m_howrecent(O *h, S s, bool on) { (void)s; h->valid = !on; }
static void m_open(O *w, S s, O *u, O *h, void *done) { (void)w; (void)s; if (!h->on || !h->valid || done) ERROR("open"); say("open %s", u->s); for (int i = 0; i < n_apps; i++) if (!strcmp(apps[i].path, u->s) && apps[i].open) go_front(apps[i].pid); }
static O *m_app(Cls *c, S s) { (void)c; (void)s; main_only("NSApplication"); return NSAPP_; }
static void m_yield(O *us, S s, O *a) { (void)us; (void)s; main_only("yield"); say("yield %d", (int)a->num); }
static bool m_isactive(O *us, S s) { (void)us; (void)s; main_only("isActive"); return active; }
static O *m_keywin(O *us, S s) { (void)us; (void)s; main_only("keyWindow"); return popup ? WINDOW_ : 0; }
static void m_orderout(O *w, S s, O *o) { (void)w; (void)s; (void)o; main_only("orderOut"); popup = false; say("popup hidden"); }

static struct { S sel; void *f; } METHODS[] = {
  {"alloc", m_alloc}, {"new", m_new}, {"autorelease", m_autorelease}, {"initWithBytes:length:encoding:", m_init}, {"UTF8String", m_utf8}, {"lengthOfBytesUsingEncoding:", m_len},
  {"dataWithBytes:length:", m_data}, {"length", m_len}, {"getBytes:length:", m_get}, {"array", m_array}, {"addObject:", m_add}, {"count", m_count}, {"objectAtIndex:", m_at},
  {"dictionaryWithObject:forKey:", m_dict}, {"objectForKey:", m_entry}, {"intValue", m_int}, {"generalPasteboard", m_general}, {"changeCount", m_changes}, {"respondsToSelector:", m_responds},
  {"accessBehavior", m_access}, {"pasteboardItems", m_items}, {"types", m_types}, {"dataForType:", m_datafor}, {"stringForType:", m_stringfor}, {"setData:forType:", m_setdata},
  {"setString:forType:", m_setstring}, {"setDataProvider:forTypes:", m_setprovider}, {"clearContents", m_clear}, {"prepareForNewContentsWithOptions:", m_prepare}, {"writeObjects:", m_write},
  {"sharedWorkspace", m_workspace}, {"notificationCenter", m_center}, {"addObserver:selector:name:object:", m_observe}, {"removeObserver:", m_unobserve}, {"userInfo", m_info},
  {"frontmostApplication", m_front}, {"processIdentifier", m_pid}, {"bundleIdentifier", m_bundle}, {"bundleURL", m_bundleurl}, {"executableURL", m_execurl}, {"localizedName", m_name}, {"path", m_path},
  {"runningApplicationWithProcessIdentifier:", m_withpid}, {"activateWithOptions:", m_activate}, {"isTerminated", m_ended}, {"isHidden", m_hidden}, {"unhide", m_unhide}, {"configuration", m_how},
  {"setActivates:", m_howact}, {"setAddsToRecentItems:", m_howrecent}, {"openApplicationAtURL:configuration:completionHandler:", m_open}, {"sharedApplication", m_app},
  {"yieldActivationToApplication:", m_yield}, {"isActive", m_isactive}, {"keyWindow", m_keywin}, {"orderOut:", m_orderout},
};
__attribute__((used)) static void *find_method(O *o, S sel) {
  if (o->magic != CLASS) check(o, sel);
  for (unsigned i = 0; i < sizeof METHODS / sizeof *METHODS; i++) if (!strcmp(METHODS[i].sel, sel)) return METHODS[i].f;
  ERROR("no selector %s", sel); _exit(70);
}
#ifndef __x86_64__
#error "the calls of methods are written for x86-64 only"
#endif
// names.h, which run.py writes, also has one of these for each method of `Os`: `name(object, a, b)` puts the
// selector in second place, as objc_msgSend gets it, and jumps to what METHODS has for it.
#define METHOD(name, selector) __asm__(".section .rodata\n1: .asciz \"" selector "\"\n.text\n.globl fake_method_" #name "\nfake_method_" #name ":\n mov %r8, %r9\n mov %rcx, %r8\n mov %rdx, %rcx\n mov %rsi, %rdx\n lea 1b(%rip), %rsi\n" \
  "push %rdi\n push %rsi\n push %rdx\n push %rcx\n push %r8\n push %r9\n sub $8, %rsp\n call find_method\n mov %rax, %r11\n add $8, %rsp\n pop %r9\n pop %r8\n pop %rcx\n pop %rdx\n pop %rsi\n pop %rdi\n jmp *%r11\n");
METHODS_OF_OS

// --- orders
static void press(uint32_t type, int kc, uint64_t flags, bool repeat, int from) {
  O *e = make(EVENT); e->key = kc; e->flags = flags; e->down = type == 10; e->repeat = repeat; e->from = from; e->num = type; session_flags = flags; send_event(e, type); /* e is never released: the tap may be late */ live[EVENT]--;
}
static void copy(char *s) { // items by |, types by ;, name=text; name=*n is n bytes
  O *l = make(ARRAY); char *a, *b;
  for (char *it = strtok_r(s, "|", &a); it; it = strtok_r(0, "|", &a)) { O *i = make(ITEM); for (char *r = strtok_r(it, ";", &b); r; r = strtok_r(0, ";", &b)) { char *v = strchr(r, '='); *v++ = 0; if (*v == '*') { size_t n = atol(v + 1); char *x = calloc(1, n + 1); memset(x, 'x', n); set_rep(i, r, x, n); free(x); } else set_rep(i, r, v, strlen(v)); } l->list[l->count++] = i; }
  pthread_mutex_lock(&G); drop(board_items); board_items = l; board_count++; pthread_mutex_unlock(&G);
}
static void obey(char *l) {
  if (!*l) return;
  char w[32] = "", x[200] = "", y[200] = "", z[200] = ""; sscanf(l, "%31s %199s %199s %199s", w, x, y, z); char *rest = strchr(l, ' '); rest = rest ? rest + 1 : l + strlen(l);
  int a = atoi(x), b = atoi(y);
  if (!strcmp(w, "down") || !strcmp(w, "up") || !strcmp(w, "flags")) press(w[0] == 'd' ? 10 : w[0] == 'u' ? 11 : 12, strtol(x, 0, 0), strtoull(y, 0, 0), z[0] == 'r', z[0] == 'i' ? 77 : 0);
  else if (!strcmp(w, "allow")) trusted = a;
  else if (!strcmp(w, "tapok")) tap_ok = a;
  else if (!strcmp(w, "only")) snprintf(allowed_ids, sizeof allowed_ids, "%s", x);
  else if (!strcmp(w, "news")) { pthread_mutex_lock(&G); for (int i = 0; i < 32; i++) if (notify_ports[i]) { Msg *m = calloc(1, sizeof *m); m->next = notify_ports[i]->first; notify_ports[i]->first = m; } pthread_cond_broadcast(&C); pthread_mutex_unlock(&G); }
  else if (!strcmp(w, "tapoff")) { for (int i = 0; i < n_taps; i++) taps[i]->on = false; }
  else if (!strcmp(w, "tapdead")) { for (int i = 0; i < n_taps; i++) taps[i]->valid = false; pthread_mutex_lock(&G); n_taps = 0; pthread_mutex_unlock(&G); } // after sleep: on, and yet no key comes
  else if (!strcmp(w, "hold")) hid_flags = strtoull(x, 0, 0);
  else if (!strcmp(w, "front")) go_front(a);
  else if (!strcmp(w, "copy")) { char *s = strdup(rest); copy(s); free(s); }
  else if (!strcmp(w, "access")) access_rule = a;
  else if (!strcmp(w, "secure")) secure_pid = a;
  else if (!strcmp(w, "version")) sscanf(x, "%d.%d", &version_a, &version_b);
  else if (!strcmp(w, "layout")) snprintf(layout, sizeof layout, "%s", x);
  else if (!strcmp(w, "method")) input_method = a;
  else if (!strcmp(w, "slow")) slow_ms = a;
  else if (!strcmp(w, "busy")) { busy_ms = a; poke(); }
  else if (!strcmp(w, "tool")) tool_reads = a;
  else if (!strcmp(w, "nowrite")) no_write = a;
  else if (!strcmp(w, "popup")) popup = a;
  else if (!strcmp(w, "app")) { // app PID ID PATH
    App *p = &apps[n_apps]; memset(p, 0, sizeof *p); p->pid = a; snprintf(p->id, sizeof p->id, "%s", y[0] == '-' ? "" : y); snprintf(p->path, sizeof p->path, "%s", z); p->act = p->ax = p->open = true; n_apps++; }
  else if (!strcmp(w, "set")) { App *p = app_of(a); int v = atoi(z); // set PID what value
    if (!strcmp(y, "role")) snprintf(p->role, sizeof p->role, "%s", z[0] == '-' ? "" : z); else if (!strcmp(y, "editable")) p->editable = v; else if (!strcmp(y, "read")) p->read_ms = v; else if (!strcmp(y, "hangs")) p->hangs = v; else if (!strcmp(y, "hidden")) p->hidden = v;
    else if (!strcmp(y, "act")) p->act = v; else if (!strcmp(y, "ax")) p->ax = v; else if (!strcmp(y, "open")) p->open = v; else if (!strcmp(y, "ended")) p->ended = v; else ERROR("set %s", y); }
  else if (!strcmp(w, "board")) show_board("has");
  else if (!strcmp(w, "count")) { char s[600]; int n = 0; for (int i = 1; i < KINDS; i++) if (KIND[i][0]) n += snprintf(s + n, sizeof s - n, " %s=%d", KIND[i], live[i]); say("alive%s", s); }
  else if (!strcmp(w, "sync")) say("sync %s", x);
  else ERROR("order %s", w);
  (void)b;
}
static void *orders(void *x) { // no FILE: its lock would hold up the end of the program
  (void)x; int f = open(getenv("FAKE_MAC"), O_RDONLY); char l[4096]; size_t n = 0;
  while (f >= 0 && read(f, l + n, 1) == 1) { if (l[n] == '\n') { l[n] = 0; n = 0; obey(l); } else if (n < sizeof l - 1) n++; }
  return 0;
}
__attribute__((constructor)) static void begin(void) {
  pthread_condattr_t a; pthread_condattr_init(&a); pthread_condattr_setclock(&a, CLOCK_MONOTONIC); pthread_cond_init(&C, &a);
  if (!getenv("FAKE_MAC")) return;
  for (unsigned i = 0; i < sizeof VARS / sizeof *VARS; i++) var[i] = text(VARS[i]);
  drop(var[5]); var[5] = text("TISTypeKeyboardLayout"); YES_ = make(BOOLEAN); YES_->num = 1; var[6] = YES_;
  BOARD_ = make(BOARD); WORK = make(WORKSPACE); CENTER_ = make(CENTER); NSAPP_ = make(NSAPP); WINDOW_ = make(WINDOW); board_items = make(ARRAY);
  FILE *f = fopen(getenv("FAKE_MAC_SETUP"), "r"); char l[4096]; while (f && fgets(l, sizeof l, f)) { l[strcspn(l, "\n")] = 0; obey(l); } if (f) fclose(f);
  front_pid = next_front; next_front = 0;
  pthread_t t; pthread_create(&t, 0, orders, 0);
}
