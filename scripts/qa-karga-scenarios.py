#!/usr/bin/env python3
"""The scenarios that once broke on a phone, played again: the Android app on a phone or an emulator, a real
karga-core, and a fake Hermes whose bot does as it is told (scripts/fake_gateway.py). No Hermes and no model is needed,
and every run is the same.

    python3 scripts/qa-karga-scenarios.py --list
    python3 scripts/qa-karga-scenarios.py --phone-host 10.0.2.2 --apk <apk>          # an emulator, all of them
    python3 scripts/qa-karga-scenarios.py --bind <address>:8924 lost-answer          # a phone that reaches <address>

It drives the side-by-side build (`-Pkarga.sideBySide=true`, K62) and that one alone, and CLEARS ITS DATA: the build is
paired anew with the server of the run. With `--release` it drives the build users get instead
(scripts/throwaway-release.sh makes one), under the app's real name: on an emulator only, never on a phone. Build karga-core first (`cargo build --bins`). KARGA_ADB is the command that
reaches the phone, KARGA_EVIDENCE the folder for the evidence, both as in scripts/qa-karga-device.py. The phone is
unlocked, with a screen of a phone's size, and its files are chosen by name (Android 12 or older: later pickers show
no names).
"""

import argparse
import re
import struct
import sys
import time
import zlib

from fake_gateway import NO_CHAT, story_text
from karga_rig import BOTS, Rig, arguments, device, installed

Failed = device.Failed
SCENARIOS = {}


def scenario(issue, waits_for=None):
    """[issue] is where it was first seen. One that [waits_for] an open item is listed, and run only when named."""

    def register(function):
        function.issue, function.waits_for = issue, waits_for
        SCENARIOS[function.__name__.replace("_", "-")] = function
        return function

    return register


def new_chat(phone, bot=BOTS[0]):
    device.on_test_bot(phone, argparse.Namespace(bot=bot))


def ask(phone, prompt, answer, seconds=30):
    """[prompt] goes out and the bot's [answer] is there, whole and settled."""
    device.send(phone, prompt)
    device.settled(phone, rf"(^|\n){re.escape(answer)}\s*$", seconds)


def ran(rig, bot, *prompts):
    """The bot ran exactly these prompts, each once, in this order."""
    if (seen := rig.gateway.prompts_run(bot)) != list(prompts):
        raise Failed(f"{bot} ran {seen}, not {list(prompts)}")


def one_chat(rig):
    """Every message of the phone's went into the same chat. karga-core's own probe names a chat that cannot exist."""
    if len({params["session_id"] for _, params in rig.gateway.calls("prompt.submit")} - {NO_CHAT}) != 1:
        raise Failed("the messages went into more than one chat")


def on_screen(phone, *texts):
    """Each of [texts] stands on screen exactly once."""
    seen = phone.texts()
    for text in texts:
        if (times := seen.count(text)) != 1:
            phone.shot("not-once")
            raise Failed(f"{text!r} is on screen {times} times")


@scenario("karga #29")
def away_during_a_reply(phone, rig):
    """The app goes to the background while the bot writes, the reply ends there, and the way back shows it settled."""
    new_chat(phone)
    device.send(phone, "story 40 END-42")
    phone.wait("Stop", 20)
    phone.home()
    time.sleep(16)  # the reply takes 10 s
    phone.start()
    device.settled(phone, r"(^|\n)END-42\s*$", 20)
    phone.shot("settled")


@scenario("karga #32")
def compacted_while_away(phone, rig):
    """The connection goes in a long turn, Hermes compacts the chat and the reply ends: back online it stands under its message, whole, without Retry."""
    new_chat(phone)
    device.send(phone, "compacted 20 DONE-42")
    phone.wait("Stop", 20)
    time.sleep(3)
    phone.offline(True)
    try:
        time.sleep(35)
        phone.shot("offline")
    finally:
        phone.offline(False)
    phone.wait_gone(re.compile("^(Reconnecting|Connecting)"), 60)
    device.settled(phone, r"(^|\n)DONE-42\s*$", 40)
    phone.shot("settled")
    on_screen(phone, "compacted 20 DONE-42")
    if any("interrupted" in text for text in phone.texts()):
        raise Failed("the reply that ended is called interrupted")
    if (runs := len(rig.gateway.prompts_run(BOTS[0]))) != 1:
        raise Failed(f"the message ran {runs} times")


@scenario("karga #29")
def job_ends_while_away(phone, rig):
    """The bot writes again on its own while the app is away, in one final send: the way back shows both replies, settled."""
    new_chat(phone)
    device.send(phone, "job 8 ENDED-42")
    phone.wait("started", 20)
    phone.home()
    time.sleep(14)
    phone.start()
    device.settled(phone, r"(^|\n)ENDED-42\s*$", 20)
    phone.shot("settled")
    on_screen(phone, "started", "ENDED-42")


@scenario("karga #29, #22")
def tapped_notice(phone, rig):
    """A reply that ends while the app is away is announced, and the notice's tap opens its chat over one that still runs."""
    new_chat(phone)
    device.send(phone, "after 45 say HERE-42")
    phone.wait("Stop", 20)
    phone.tap("New chat")
    phone.wait("Ask anything")
    device.send(phone, "story 400 LATER-42")
    phone.wait("Stop", 20)
    phone.home()
    notice = phone.wait_notice(60)
    phone.note("notice.txt", notice["raw"])
    phone.tap_notice(notice["title"])
    device.settled(phone, r"^HERE-42\s*$", 30)
    phone.shot("opened")
    on_screen(phone, "after 45 say HERE-42")


@scenario("karga #22")
def question_after_kill(phone, rig):
    """A question that waits is there again after the app was ended and opened, and its answer reaches the bot."""
    new_chat(phone)
    device.send(phone, "ask Tea or coffee?[tea/coffee]")
    phone.wait(re.compile("^Pick one"), 20)
    phone.stop()
    phone.start()
    phone.wait(re.compile("^Pick one"), 40)
    phone.shot("card-again")
    device.answer_coffee(phone)
    phone.shot("answered")


@scenario("karga #28")
def asked_in_the_second_bot(phone, rig):
    """An approval and a question in a bot that is not the default one: both cards appear, and both answers reach it."""
    new_chat(phone, BOTS[1])
    device.send(phone, "approve echo ALLOWED-42")
    phone.tap("Run", 20)
    device.settled(phone, r"^echo ALLOWED-42\s*$", 20)
    phone.shot("approved")
    device.send(phone, "ask Tea or coffee?[tea/coffee]")
    phone.wait(re.compile("^Pick one"), 20)
    device.answer_coffee(phone)
    phone.shot("answered")
    ran(rig, BOTS[1], "approve echo ALLOWED-42", "ask Tea or coffee?[tea/coffee]")


def png(red, green, blue, side=64):
    """A picture of one plain colour."""

    def chunk(kind, data):
        body = kind + data
        return struct.pack(">I", len(data)) + body + struct.pack(">I", zlib.crc32(body))

    rows = (b"\0" + bytes((red, green, blue)) * side) * side
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", side, side, 8, 2, 0, 0, 0)) + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b"")


def put_picture(phone, rig, name, colour):
    """The picture is among the phone's own, where its picker finds it."""
    local = rig.folder / name
    local.write_bytes(png(*colour))
    phone.raw("push", str(local), f"/sdcard/Pictures/{name}")
    phone.shell(f"am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Pictures/{name}")
    if phone.shell("getprop ro.kernel.qemu").strip() == "1":
        # a new emulator's picker remembers that there was no picture at all; on a phone nothing but Karga's own build is touched
        phone.shell("am force-stop com.android.providers.media; pm clear com.android.documentsui")


@scenario("karga-dev #21")
def picture_then_offline(phone, rig):
    """A picture is attached, the network goes for 35 s, and the message sent afterwards has it."""
    put_picture(phone, rig, "karga-red.png", (220, 30, 30))
    new_chat(phone)
    device.add_picture(phone, "karga-red.png")
    phone.offline(True)
    try:
        time.sleep(35)
        phone.shot("offline")
    finally:
        phone.offline(False)
    phone.wait_gone(re.compile("^(Reconnecting|Connecting)"), 60)
    device.send(phone, "picture")
    device.settled(phone, r"^1 picture: [0-9a-f]{8}\s*$", 40)
    phone.shot("arrived")


@scenario("karga #23")
def restart_then_send(phone, rig):
    """The server restarts in mid-chat, and is not ready for the chat at once: the next message still goes into it."""
    new_chat(phone)
    ask(phone, "say FIRST-42", "FIRST-42")
    rig.restart()
    phone.wait_gone(re.compile("^(Reconnecting|Connecting)"), 60)
    rig.gateway.refuse("prompt.submit", "permission_denied", field="subscription", detail="resume required")
    ask(phone, "say SECOND-42", "SECOND-42", 60)
    phone.shot("same-chat")
    on_screen(phone, "say FIRST-42", "FIRST-42", "say SECOND-42", "SECOND-42")
    one_chat(rig)


@scenario("karga #30")
def new_chat_in_the_drawer(phone, rig):
    """A chat of a minute ago is in the drawer, beside the stored ones, and opens from it."""
    rig.gateway.seed_chat(BOTS[0], 12, title="An older chat", started_at=time.time() - 3 * 86400)
    new_chat(phone)
    ask(phone, "say LISTED-42", "LISTED-42")
    new_chat(phone)
    phone.tap("Menu")
    phone.wait("An older chat", 20)
    phone.shot("drawer")
    phone.tap("say LISTED-42", 5)
    device.settled(phone, r"^LISTED-42\s*$", 20)
    phone.shot("opened")


@scenario("karga-dev #21, #24")
def lost_answer(phone, rig):
    """A message goes out and its answer is lost with the socket: it is sent again, runs once, and stands there once."""
    new_chat(phone)
    ask(phone, "say WARM-42", "WARM-42")
    rig.gateway.lose_answer("prompt.submit")
    device.send(phone, "say ONCE-42")
    rig.gateway.wait_call("prompt.submit", 20)
    time.sleep(1)
    rig.gateway.drop_sockets()
    device.settled(phone, r"^ONCE-42\s*$", 90)
    time.sleep(3)
    phone.shot("once")
    on_screen(phone, "say ONCE-42", "ONCE-42")
    ran(rig, BOTS[0], "say WARM-42", "say ONCE-42")


def whole_after_drops(phone, rig):
    """A long reply streams while the socket drops twice; at its end the screen has exactly what the bot wrote."""
    device.send(phone, "story 60 END-42")
    phone.wait("Stop", 20)
    for _ in range(2):
        time.sleep(3)
        rig.gateway.drop_sockets()
    device.settled(phone, r"(^|\n)END-42\s*$", 60)
    phone.shot("settled")
    # a paragraph's text is read whole, also the part above the screen
    if not any(text.split("\n")[0] == story_text(60) for text in phone.texts()):
        phone.note("reply.txt", "\n---\n".join(phone.texts()))
        raise Failed("the reply is not the text the bot wrote (reply.txt)")


@scenario("karga #23, #29")
def socket_lost_in_a_reply(phone, rig):
    """The socket drops twice while a reply streams: the reply is whole at the end, and nothing of it stands twice."""
    new_chat(phone)
    ask(phone, "say WARM-42", "WARM-42")
    whole_after_drops(phone, rig)
    ran(rig, BOTS[0], "say WARM-42", "story 60 END-42")


@scenario("BL-61")
def socket_lost_in_a_first_reply(phone, rig):
    """The same in a new chat's first reply, which another part of the app follows."""
    new_chat(phone)
    whole_after_drops(phone, rig)


@scenario("BL-95")
def pieces_that_never_came(phone, rig):
    """Three pieces of a reply reach nobody: when it has ended, the screen has the whole text the bot wrote."""
    new_chat(phone)
    rig.gateway.swallow("message.delta", 40, 3)
    device.send(phone, "story 60 END-42")
    device.settled(phone, r"(^|\n)END-42\s*$", 60)
    phone.shot("settled")
    if not any(text.split("\n")[0] == story_text(60) for text in phone.texts()):
        phone.note("reply.txt", "\n---\n".join(phone.texts()))
        raise Failed("the reply is not the text the bot wrote (reply.txt)")


@scenario("karga-dev #21, #24")
def sent_offline(phone, rig):
    """Two messages are sent with no network and the app is ended: with the network back both arrive, once, in order."""
    new_chat(phone)
    ask(phone, "say FIRST-42", "FIRST-42")
    phone.offline(True)
    try:
        time.sleep(6)
        device.send(phone, "say SECOND-42")
        device.send(phone, "say THIRD-42")
        phone.shot("waiting")
        phone.stop()
        phone.start()
        time.sleep(6)
    finally:
        phone.offline(False)
    device.settled(phone, r"^THIRD-42\s*$", 90)
    time.sleep(2)
    phone.shot("arrived")
    on_screen(phone, "SECOND-42", "THIRD-42")
    ran(rig, BOTS[0], "say FIRST-42", "say SECOND-42", "say THIRD-42")
    one_chat(rig)


@scenario("BL-20")
def shared_text(phone, rig):
    """Text shared from another app stands in the composer, and nothing is sent."""
    new_chat(phone)
    phone.shell(f"am start -W -n {device.ACTIVITY} -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT SHARED-42")
    phone.wait(re.compile("SHARED-42"), 10)
    phone.shot("shared")
    if rig.gateway.prompts_run():
        raise Failed("a shared text was sent by itself")


@scenario("BL-20")
def shared_file_refused(phone, rig):
    """A file that cannot be read, shared while Karga does not run: its tile says so beside the text shared with it."""
    phone.stop()
    phone.shell(
        f"am start -W -n {device.ACTIVITY} -a android.intent.action.SEND -t image/png --es android.intent.extra.TEXT SHARED-43"
        " --eu android.intent.extra.STREAM content://com.karga.nobody/gone.png"
    )
    phone.wait("Could not attach. Try again.", 40)
    phone.wait(re.compile("SHARED-43"), 10)
    phone.shot("refused")
    if rig.gateway.prompts_run():
        raise Failed("a share was sent by itself")


@scenario("BL-23")
def microphone_refused(phone, rig):
    """The microphone is refused twice, by Karga's question and by Android's: typing goes on, and a yes in the settings is seen without a restart."""
    rig.offer_dictation(phone)
    phone.stop()  # the next start reads it as it connects
    new_chat(phone)
    question, off = "Allow Karga to record audio?", "Microphone is off for Karga"
    phone.tap("Dictate")
    phone.wait(question)
    phone.tap("Don't allow")
    phone.wait_gone(question)
    phone.type("typed")
    phone.wait("typed")
    phone.shell("input keyevent " + "KEYCODE_DEL " * 6)
    phone.tap("Dictate")
    phone.tap("While using the app")
    phone.tap(re.compile("^(Deny|Don.t allow)$", re.I))  # Android's own dialog
    phone.wait(off)
    phone.shot("microphone-off")
    running = phone.pid()
    phone.tap("Open settings")
    # the switches of that page, not `pm grant`: that one leaves Android's audio service refusing
    permissions = re.compile("^(App )?permissions$", re.I)
    for _ in range(4):
        if phone.find(permissions):
            break
        phone.shell("input swipe 540 1500 540 900 400")
        time.sleep(1)
    phone.tap(permissions)
    phone.tap(re.compile("^Microphone$", re.I))
    phone.tap(re.compile("^(Allow|Allow only while using the app|While using the app)$"))
    for _ in range(8):  # back out of the pages, to Karga or to the home screen, as the phone has it
        if re.search(rf"launcher|{re.escape(device.PACKAGE)}/", phone.shell("dumpsys window | grep mCurrentFocus")):
            break
        phone.shell("input keyevent KEYCODE_BACK")
        time.sleep(1.5)
    phone.start()
    phone.wait_gone(off)
    if phone.pid() != running:
        raise Failed("the app was started anew, so this proves nothing")
    phone.tap("Dictate")
    phone.wait("Cancel recording")
    phone.shot("recording")
    phone.tap("Cancel recording")


def drawer_row(phone, title, long=False):
    """The chat [title] is tapped in the drawer, or held for its actions."""
    phone.tap("Menu")
    box = phone.wait(title, 20)[0]
    x, y = (box[0] + box[2]) // 2, (box[1] + box[3]) // 2
    phone.shell(f"input swipe {x} {y} {x} {y} 900" if long else f"input tap {x} {y}")
    time.sleep(1)


@scenario("BL-24")
def drawer_over_a_reply(phone, rig):
    """Another chat opens from the drawer while a reply runs; back in the first one, that reply is there, whole and once."""
    new_chat(phone)
    ask(phone, "say OTHER-42", "OTHER-42")
    new_chat(phone)
    device.send(phone, "story 240 END-42")  # a minute
    phone.wait("Stop", 20)
    drawer_row(phone, "say OTHER-42")
    device.settled(phone, r"^OTHER-42\s*$", 20)
    phone.shot("the-other-chat")
    if any("END-42" in text for text in phone.texts()):
        raise Failed("the reply of the first chat is in the second")
    drawer_row(phone, "story 240 END-42")
    phone.wait("Stop", 20)  # it runs still
    device.settled(phone, r"(^|\n)END-42\s*$", 90)
    phone.shot("back")
    if not any(text.split("\n")[0] == story_text(240) for text in phone.texts()):
        phone.note("reply.txt", "\n---\n".join(phone.texts()))
        raise Failed("the reply is not the text the bot wrote (reply.txt)")
    ran(rig, BOTS[0], "say OTHER-42", "story 240 END-42")


@scenario("BL-24")
def delete_the_restored_chat(phone, rig):
    """The chat a launch restored is deleted from the drawer: a new chat is there, and no later connection asks about the old one."""
    new_chat(phone)
    ask(phone, "say GONE-42", "GONE-42")
    phone.stop()
    phone.start()
    phone.wait(re.compile("^GONE-42"), 60)
    drawer_row(phone, "say GONE-42", long=True)
    phone.tap("Delete")
    phone.wait("Delete this chat?")
    phone.tap(max((hit for hit in phone.nodes() if hit[0] == "Delete"), key=lambda hit: hit[1][1])[1:] + ("",))
    phone.wait_gone(re.compile("GONE-42"), 20)
    phone.shot("deleted")
    before = len(rig.gateway.calls())
    rig.gateway.drop_sockets()
    time.sleep(6)
    asked = [method for method, params in rig.gateway.calls()[before:] if params.get("session_id") not in (None, NO_CHAT)]
    if asked:
        raise Failed(f"the deleted chat was asked about after a reconnect: {asked}")
    if phone.find("Search chats"):
        phone.shell("input keyevent KEYCODE_BACK")
    ask(phone, "say NEXT-42", "NEXT-42")
    on_screen(phone, "say NEXT-42", "NEXT-42")


@scenario("BL-26")
def search_an_old_chat(phone, rig):
    """A chat older than the thousand the drawer reads is found by its title, and opens."""
    now = time.time()
    for number in range(1100):
        rig.gateway.seed_chat(BOTS[0], 2, title=f"Chat number {number}", started_at=now - 3600 * (number + 1))
    rig.gateway.seed_chat(BOTS[0], 4, title="The needle of 42", started_at=now - 86400 * 400)
    new_chat(phone)
    phone.tap("Menu")
    phone.wait("Chat number 0", 40)
    phone.tap("Search chats")
    phone.type("needle")
    phone.wait("The needle of 42", 15)
    phone.shot("found")
    if len(asked := [p for _, p in rig.gateway.calls("session.list") if p.get("query")]) > 6:
        raise Failed(f"the server was asked {len(asked)} times for one word")
    phone.tap("The needle of 42")
    phone.wait("Copy", 30)
    phone.shot("opened")


@scenario("BL-63")
def picture_to_another_chat(phone, rig):
    """A picture is staged, another chat is opened from the drawer, and the message sent there has it; the first chat's next one has none."""
    put_picture(phone, rig, "karga-red.png", (220, 30, 30))
    new_chat(phone)
    ask(phone, "say OTHER-42", "OTHER-42")
    new_chat(phone)
    ask(phone, "say FIRST-42", "FIRST-42")
    device.add_picture(phone, "karga-red.png")
    drawer_row(phone, "say OTHER-42")
    device.settled(phone, r"^OTHER-42\s*$", 30)
    phone.wait("karga-red.png", 10)
    phone.shot("travelled")
    device.send(phone, "picture")
    device.settled(phone, r"^1 picture: [0-9a-f]{8}\s*$", 60)
    drawer_row(phone, "say FIRST-42")
    device.settled(phone, r"^FIRST-42\s*$", 30)
    ask(phone, "picture", "No pictures.", 60)


@scenario("BL-65")
def compress(phone, rig):
    """A nearly full chat says so; Compress conversation runs, its row stands meanwhile, and the banner goes with the counters."""
    seeded = rig.gateway.seed_chat(BOTS[0], 60, title="A full chat", started_at=time.time() - 3600)
    chat = seeded if isinstance(seeded, str) else seeded.id
    rig.gateway.usage(BOTS[0], chat, 90)
    rig.gateway.lag("session.mutate", 8)
    phone.stop()
    phone.start()
    drawer_row(phone, "A full chat")
    phone.wait("Context is 90% full.", 40)
    phone.shot("banner")
    phone.tap("Details")
    phone.tap("Compress conversation")
    phone.wait("Compressing context", 10)
    phone.shot("running")
    phone.wait("Compressed context", 60)
    phone.wait_gone("Context is 90% full.", 20)
    phone.shot("compressed")
    if len(asked := [p for _, p in rig.gateway.calls("session.mutate") if p.get("operation") == "compress"]) != 1:
        raise Failed(f"the server was asked to compress {len(asked)} times")
    ask(phone, "say AFTER-42", "AFTER-42", 60)


def drive_the_release():
    """The scripts drive the app's real name from here on. An emulator's own answer is asked for first: on a phone that
    name is somebody's chat."""
    if device.Phone("release").shell("getprop ro.kernel.qemu").strip() != "1":
        sys.exit("--release is for an emulator: on a phone the app of that name is in use")
    device.drive("com.karga.android")


def play(name, args):
    """One scenario on a server and a pairing of its own; the evidence is kept whatever it saw."""
    phone, rig, failure = device.Phone(name), None, None
    try:
        phone.ready()
        rig = Rig(args.bind, args.core, args.phone_host)
        phone.clear_log()
        rig.pair(phone)
        SCENARIOS[name](phone, rig)
    except Failed as why:
        failure = str(why)
    except TimeoutError as why:
        failure = f"the server saw no such call: {why}"
    try:
        phone.offline(False)  # a scenario that ended half-way leaves the phone with its network
        if phone.close():
            failure = failure or "the app crashed (crashes.log)"
    except Failed as lost:
        failure = failure or f"the app's log could not be read: {lost}"
    if rig:
        phone.note("calls.txt", "\n".join(f"{method} {str(params)[:300]}" for method, params in rig.gateway.calls()))
        rig.close(keep=phone.folder)
    print(f"{'FAIL' if failure else 'PASS'} {name}{': ' + failure if failure else ''}\n     evidence: {phone.folder}", flush=True)
    return not failure


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("scenario", nargs="*", help="which to run (default: all that wait for nothing)")
    parser.add_argument("--list", action="store_true", help="the scenarios, where each was first seen, and what it proves")
    parser.add_argument("--release", action="store_true", help="an emulator only: drive the release build, under the app's real name")
    arguments(parser)
    args = parser.parse_args()
    if args.list:
        for name, function in SCENARIOS.items():
            waits = f" [waits for {function.waits_for}]" if function.waits_for else ""
            print(f"{name:24} {function.issue}{waits}\n{'':24} {(function.__doc__ or '').strip()}")
        return 0
    if unknown := set(args.scenario) - set(SCENARIOS):
        parser.error(f"no such scenario: {', '.join(sorted(unknown))}")
    if args.release:
        drive_the_release()
    if args.apk:
        try:
            installed(device.Phone("install"), args.apk)
        except Failed as why:
            sys.exit(str(why))
    names = args.scenario or [name for name, function in SCENARIOS.items() if not function.waits_for]
    held = [play(name, args) for name in names]
    print(f"{sum(held)} of {len(held)} scenarios held")
    return 0 if all(held) else 1


if __name__ == "__main__":
    sys.exit(main())
