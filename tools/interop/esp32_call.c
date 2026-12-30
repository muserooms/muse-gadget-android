/* Drives the official ESP32 call core (muse_voice_call_core.c) for esp32_peer.py: one server event per line on
 * stdin. After each, for "turns": whether Muse works, a turn is open, and its reply is over (1 or 0). For "gate":
 * what happens to audio (0 dropped, 1 held, 2 played, -1 not audio) and which sound is flushed (playing, waiting).
 * A line "reset" starts a new call. */
#include <stdio.h>
#include <string.h>

#include "muse_voice_call_core.h"

static const muse_vc_limits_t LIMITS = { 1000000, 1000000, 1000000, 1000000, 1000000, 1000000 };
static const char SESSION[] = "{\"type\":\"hatch.voice.session\",\"call_id\":\"c\",\"session_id\":\"s\"}";

static void turns_event(const char *line)
{
    static muse_vc_turns_t turns;
    static muse_vc_call_t call;
    muse_vc_event_t ev;
    bool reset = !strcmp(line, "reset");
    if (reset) {
        muse_vc_call_init(&call, &LIMITS, &turns);
        muse_vc_call_begin(&call, "c", NULL, 0);
        muse_vc_call_head(&call, 200, 0);
        line = SESSION;
    }
    if (muse_vc_parse_event(line, strlen(line), &ev)) {
        muse_vc_call_event(&call, &ev, 0);
    }
    if (reset) {
        return;
    }
    if (call.state != MUSE_VC_LIVE) {
        printf("ended\n");
        return;
    }
    /* The last as muse_voice_call.cpp's ST_REPLY_OVER. */
    printf("%d %d %d\n", muse_vc_call_working(&call), turns.n_active > 0, !call.awaiting_reply && !call.open_response[0]);
}

static void gate_event(const char *line)
{
    static muse_vc_reply_gate_t gate;
    muse_vc_event_t ev;
    if (!strcmp(line, "reset")) {
        muse_vc_reply_gate_init(&gate);
        return;
    }
    int verdict = -1;
    if (muse_vc_parse_event(line, strlen(line), &ev)) {
        if (ev.kind == MUSE_VC_EV_AUDIO) {
            verdict = muse_vc_reply_gate_audio(&gate, &ev);
        } else {
            if (ev.kind == MUSE_VC_EV_SPEECH_STARTED) {
                muse_vc_reply_gate_press(&gate);   /* hands-free, each speech is a press of its own */
            }
            muse_vc_reply_gate_event(&gate, &ev);
        }
    }
    uint8_t flush = muse_vc_reply_gate_take_flush(&gate);
    printf("%d %d %d\n", verdict, !!(flush & MUSE_VC_GATE_FLUSH_PLAYING), !!(flush & MUSE_VC_GATE_FLUSH_WAITING));
}

int main(int argc, char **argv)
{
    static char line[MUSE_VC_LINE_MAX];
    bool gate = argc > 1 && !strcmp(argv[1], "gate");
    while (fgets(line, sizeof(line), stdin)) {
        line[strcspn(line, "\r\n")] = '\0';
        if (gate) {
            gate_event(line);
        } else {
            turns_event(line);
        }
    }
    return 0;
}
