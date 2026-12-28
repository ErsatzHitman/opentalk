/* The one piece of the microphone code that is not Blood: what runs on CoreAudio's realtime thread.
 * Blood (0.0.25) has no atomics on memory shared with C callbacks. A lock-free ring: the callback adds
 * mono f32, the recorder task takes them. */
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>

#define FRAMES (1u << 18) /* more than 5 s at 48 kHz */

typedef struct {
    _Alignas(64) atomic_uint_least64_t head; /* frames written; only the callback stores it */
    _Alignas(64) atomic_uint_least64_t tail; /* frames taken; only the recorder stores it */
    _Alignas(64) atomic_uint_least64_t calls, dropped;
    float data[FRAMES];
} Ring;

/* AudioBuffer and AudioBufferList, <CoreAudioTypes/CoreAudioBaseTypes.h> */
typedef struct { uint32_t channels, bytes; const float *data; } Buffer;
typedef struct { uint32_t count; Buffer buffers[1]; } BufferList;

void *mic_ring_new(void) {
    void *p = NULL;
    if (posix_memalign(&p, 64, sizeof(Ring)) != 0) return NULL;
    __builtin_memset(p, 0, sizeof(Ring));
    return p;
}

/* AudioDeviceIOProc. The first input stream that is on, its channels averaged. */
int32_t mic_io_proc(uint32_t dev, const void *now, const BufferList *in, const void *in_at, void *out, const void *out_at, void *user) {
    (void)dev, (void)now, (void)in_at, (void)out, (void)out_at;
    Ring *r = user;
    for (uint32_t i = 0; i < in->count; i++) {
        const Buffer *b = &in->buffers[i];
        if (!b->data || !b->channels) continue;
        uint32_t ch = b->channels;
        uint64_t frames = b->bytes / sizeof(float) / ch;
        uint64_t head = atomic_load_explicit(&r->head, memory_order_relaxed);
        uint64_t space = FRAMES - (head - atomic_load_explicit(&r->tail, memory_order_acquire));
        uint64_t n = frames < space ? frames : space;
        float inv = 1.0f / (float)ch;
        for (uint64_t f = 0; f < n; f++) {
            float sum = 0;
            for (uint32_t c = 0; c < ch; c++) sum += b->data[f * ch + c];
            r->data[(head + f) & (FRAMES - 1)] = sum * inv;
        }
        atomic_store_explicit(&r->head, head + n, memory_order_release);
        atomic_fetch_add_explicit(&r->dropped, frames - n, memory_order_relaxed);
        break;
    }
    atomic_fetch_add_explicit(&r->calls, 1, memory_order_release);
    return 0;
}

/* Up to `max` frames into `out`; how many. */
uint64_t mic_ring_take(Ring *r, float *out, uint64_t max) {
    uint64_t tail = atomic_load_explicit(&r->tail, memory_order_relaxed);
    uint64_t n = atomic_load_explicit(&r->head, memory_order_acquire) - tail;
    if (n > max) n = max;
    for (uint64_t i = 0; i < n; i++) out[i] = r->data[(tail + i) & (FRAMES - 1)];
    atomic_store_explicit(&r->tail, tail + n, memory_order_release);
    return n;
}

void mic_ring_clear(Ring *r) { atomic_store_explicit(&r->tail, atomic_load_explicit(&r->head, memory_order_acquire), memory_order_release); }
uint64_t mic_ring_calls(Ring *r) { return atomic_load_explicit(&r->calls, memory_order_acquire); }
uint64_t mic_ring_dropped(Ring *r) { return atomic_load_explicit(&r->dropped, memory_order_relaxed); }

/* AudioQueueOutputCallback: a cue fits into one buffer, there is nothing to refill. */
void mic_cue_done(void *user, void *queue, void *buffer) { (void)user, (void)queue, (void)buffer; }
