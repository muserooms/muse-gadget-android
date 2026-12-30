"""Compare Kotlin with the official ESP32 firmware: its C call core, built for this computer, and its constants."""
import base64
import json
import os
import random
import re
import shlex
import subprocess
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
KOTLIN = HERE.parents[1] / "media-rtc/src/main/java/io/github/muserooms/muse/protocol"

# The firmware's value of each constant Kotlin takes from it: (its file, its name, our file, our name, our unit in its units).
CONSTANTS = [
    ("muse_voice.c", "CALL_REPLY_QUIET_US", "VoicePlayback.kt", "REPLY_QUIET_MS", 1000),
    ("muse_voice_call_core.h", "MUSE_VC_FRAME", "VoiceCall.kt", "FRAME_SAMPLES", 1),
    ("muse_voice_call_core.h", "MUSE_VC_WIRE_RATE", "VoiceCall.kt", "SAMPLE_RATE", 1),
]


def number(path, pattern):
    found = re.findall(pattern, path.read_text(encoding="utf-8"), re.M)
    if len(found) != 1:
        raise AssertionError(f"{path.name}: expected one {pattern}, found {len(found)}")
    return int(found[0].replace("_", ""))


def verify_constants(muse):
    for theirs, name, ours, constant, scale in CONSTANTS:
        official = number(muse / theirs, rf"^#define +{name} +(\d+)\b")
        value = number(KOTLIN / ours, rf"\bconst val {constant} = ([\d_]+)L?\b")
        if value * scale != official:
            raise AssertionError(f"{constant} is {value}, but {name} in the ESP32 firmware is {official}")
    # The time words get before their first sound has no name in the firmware.
    official = number(muse / "muse_voice.c", r"\bcaption_until = now \+ (\d+);")
    if number(KOTLIN / "VoicePlayback.kt", r"\bconst val REPLY_WORDS_MS = ([\d_]+)L\b") * 1000 != official:
        raise AssertionError("REPLY_WORDS_MS differs from caption_until in muse_voice.c")


def event(kind, **fields):
    return {"type": kind, **fields}


def started(turn, item):
    return event("hatch.voice.turn_started", submission_message_id=turn, item_id=item)


def settled(turn, pending=None):
    return event("hatch.voice.turn_settled", response_message_id=turn,
                 **({} if pending is None else {"async_handoffs_pending": pending}))


def created(response, turn=None):
    return event("response.created", response={"id": response, **({"submission_message_id": turn} if turn else {})})


def done(response):
    return event("response.done", response={"id": response, "status": "completed"})


def suppressed(item):
    return event("hatch.voice.input_suppressed", item_id=item)


def speech(item):
    return event("input_audio_buffer.speech_started", item_id=item)


def audio(provider):
    return event("continuous_audio_video.delta", response_id=provider,
                 audio_delta={"audio_frames": base64.b64encode(b"\0\x10" * 8).decode()})


CALLS = {
    "answered": [started("t", "i"), created("r", "t"), done("r"), settled("t", 0)],
    "no turn marked": [started("t", "i"), created("r"), done("r"), settled("t")],
    "early media": [created("r"), started("t", "i"), done("r")],
    "settled without a response": [started("t", "i"), settled("t")],
    "settled before its response is done": [started("t", "i"), created("r", "t"), settled("t"), done("r")],
    "delegated work reports back": [started("t", "i"), created("r", "t"), done("r"), settled("x", 1),
                                    started("u", "i"), created("s", "u"), done("s"), settled("u", 0)],
    "talked over": [started("t", "i"), created("r", "t"), started("u", "j"), done("r"), settled("t", 0),
                    created("s", "u"), done("s")],
    "suppressed": [started("t", "i"), suppressed("i")],
    "suppressed before its turn": [suppressed("i"), started("t", "i"), started("u", "j"), created("r", "u"), done("r")],
}


# Reply audio, once the caller has spoken: Kotlin follows the firmware's push-to-talk gate, with each speech a press.
REPLIES = {
    "answered": [speech("i"), audio("a"), started("t", "i"), created("r", "t"), audio("a"), done("r"), audio("a")],
    "a search reports back": [speech("i"), started("t", "i"), created("r"), audio("a"), done("r"),
                              speech("j"), started("u", "j"), created("s"), audio("b"), done("s"),
                              started("v", "i"), created("q"), audio("c"), done("q")],
    "a search reports back too early": [speech("i"), started("t", "i"), speech("j"), started("u", "j"), created("s"),
                                        audio("b"), started("v", "i"), audio("c"), done("s"), audio("d")],
    "a filler line, then the answer": [speech("i"), started("t", "i"), created("r"), audio("a"), done("r"),
                                       created("s"), audio("b"), audio("a")],
    "the latest question again": [speech("i"), started("t", "i"), created("r"), audio("a"), done("r"), started("v", "h"),
                                  audio("b"), started("w", "i"), audio("b"), audio("c")],
}


def random_turns(rng):
    """A call that a server could send in any order: names repeat, answers come late or for something else."""
    items = {f"t{n}": f"i{rng.randrange(3)}" for n in range(5)}
    turns, responses, call = list(items), [f"r{n}" for n in range(4)], []
    for _ in range(rng.randrange(4, 14)):
        turn, response = rng.choice(turns), rng.choice(responses)
        call.append(rng.choice([
            lambda: started(turn, items[turn]),
            lambda: settled(turn, rng.choice([None, 0, 0, 1])),
            lambda: created(response, rng.choice([None, turn])),
            lambda: done(response),
            lambda: suppressed(items[turn]),
        ])())
    return call


def random_replies(rng):
    """Speech, then turns, responses and audio for what was said and for earlier items. Each speech has its own item."""
    said, call = ["i0"], [speech("i0")]
    for n in range(rng.randrange(5, 25)):
        response = f"r{rng.randrange(4)}"
        choice = rng.choice("ssttttccdddaaaaaa")
        if choice == "s":
            said.append(f"i{len(said)}")
            call.append(speech(said[-1]))
        elif choice == "t":
            call.append(started(f"t{n}", rng.choice([said[-1], said[-1], rng.choice(said), "earlier"])))
        else:
            call.append({"c": created, "d": done, "a": lambda r: audio("p" + r)}[choice](response))
    return call


def build(muse, out):
    subprocess.run([*shlex.split(os.environ.get("CC", "cc")), "-std=c11", "-O1", "-I", str(muse), str(HERE / "esp32_call.c"),
                    str(muse / "muse_voice_call_core.c"), "-lm", "-o", str(out)], check=True)


def official_states(binary, mode, calls):
    text = "".join("reset\n" + "".join(json.dumps(e) + "\n" for e in call) for call in calls)
    lines = iter(subprocess.run([str(binary), mode], input=text, capture_output=True, text=True, check=True).stdout.splitlines())
    return [[next(lines) for _ in call] for call in calls]


def kotlin_turns(kt, call):
    return [" ".join(str(int(v)) for v in state) for state in kt.call("call_turns", {"events": call})["states"]]


def kotlin_gate(kt, call):
    out = kt.call("voice", {"events": call})
    # The caller's own speech flushes everything in Kotlin; the firmware's press does it elsewhere.
    return [f"{verdict} {int(playing)} {int(waiting)}" if "speech" not in e["type"] else "-1 0 0"
            for e, verdict, (playing, waiting) in zip(call, out["audio"], out["flushes"], strict=True)]


def compare(binary, mode, calls, kotlin):
    for (name, call), theirs in zip(calls.items(), official_states(binary, mode, calls.values()), strict=True):
        for step, (ours, line) in enumerate(zip(kotlin(call), theirs, strict=True)):
            if ours != line:
                raise AssertionError(f"ESP32 {mode} '{name}', step {step}: {ours}, official {line}\n"
                                     + "\n".join(map(json.dumps, call[:step + 1])))


def verify_esp32(kt, sdk):
    muse = Path(sdk) / "esp32/components/muse"
    verify_constants(muse)
    rng = random.Random(20261230)
    turns = {**CALLS, **{f"random {n}": random_turns(rng) for n in range(2000)}}
    replies = {**REPLIES, **{f"random {n}": random_replies(rng) for n in range(2000)}}
    with tempfile.TemporaryDirectory() as tmp:
        binary = Path(tmp) / "call"
        build(muse, binary)
        compare(binary, "turns", turns, lambda call: kotlin_turns(kt, call))
        compare(binary, "gate", replies, lambda call: kotlin_gate(kt, call))
    print(f"PASS: ESP32 call core ({len(turns)} calls of open turns and {len(replies)} of reply audio) and {len(CONSTANTS) + 1} constants")
