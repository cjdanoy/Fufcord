# Proves fufaudio.exe really captures what Windows is playing. Run on a Windows machine with an
# audio output (the CI job installs a virtual one). Plays a 440 Hz tone and checks three things:
#   1. normal capture hears it,
#   2. capture that excludes the PLAYER's own process tree does not (that's the no-echo feature),
#   3. the plain device-loopback fallback hears it too.
import math, struct, subprocess, sys, time, wave, os

EXE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fufaudio.exe")
TONE = os.path.abspath("tone.wav")
w = wave.open(TONE, "wb"); w.setnchannels(2); w.setsampwidth(2); w.setframerate(48000)
frames = bytearray()
for i in range(48000 * 90):
    v = int(12000 * math.sin(2 * math.pi * 440 * i / 48000)); frames += struct.pack("<hh", v, v)
w.writeframes(bytes(frames)); w.close()

player = subprocess.Popen(["powershell", "-NoProfile", "-Command", "(New-Object System.Media.SoundPlayer '%s').PlaySync()" % TONE])
bystander = subprocess.Popen(["ping", "-n", "60", "127.0.0.1"], stdout=subprocess.DEVNULL)
time.sleep(2.5)

def capture(label, args, secs=3.0):
    out = "cap_%s.bin" % label
    with open(out, "wb") as f:
        p = subprocess.Popen([EXE] + args, stdout=f, stderr=subprocess.PIPE)
        time.sleep(secs)
        code = p.poll()
        if code is None: p.kill()
        err = p.communicate()[1].decode("utf-8", "replace").strip()
    data = open(out, "rb").read()
    res = {"label": label, "exit_early": code, "stderr": err, "bytes": len(data), "mode": None, "rate": None, "peak": 0, "seconds": 0}
    if len(data) >= 12 and data[:4] == b"FUFA":
        res["rate"], res["mode"] = struct.unpack("<II", data[4:12])
        body = data[12:]; n = len(body) // 2
        if n:
            s = struct.unpack("<%dh" % n, body[: n * 2])
            res["peak"] = max(abs(x) for x in s[:: 7])
            res["seconds"] = round(n / 2 / res["rate"], 2)
    print(res, flush=True)
    return res

a = capture("hears_others", [str(bystander.pid)])
b = capture("excludes_player", [str(player.pid)])
c = capture("device_fallback", ["--device"])

# 4. the real packaged app: can Fufcord.exe itself find, launch and hear the helper?
app_ok = None
APP = os.environ.get("FUF_APP_EXE", "")
if APP and os.path.exists(APP):
    import json
    report = os.path.abspath("app-selftest.json")
    env = dict(os.environ, FUF_SELFTEST_OUT=report)
    try:
        code = subprocess.run([APP, "--selftest-audio", "--disable-gpu"], env=env, timeout=60).returncode
    except Exception as e:
        code = "did not finish: %s" % e
    res = json.load(open(report)) if os.path.exists(report) else {}
    print({"label": "packaged_app", "exit": code, **res}, flush=True)
    app_ok = bool(res.get("exists") and res.get("header") and res.get("mode") == 1 and res.get("peak", 0) > 2000)
# 5. push-to-talk helper: press F8 with a synthetic key event and check it reports down then up
key_ok = None
KEY = os.path.join(os.path.dirname(os.path.abspath(__file__)), "fufkey.exe")
if os.path.exists(KEY):
    import ctypes
    kp = subprocess.Popen([KEY, "119", str(os.getpid())], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    time.sleep(0.6)
    ctypes.windll.user32.keybd_event(0x41, 0, 0, 0); time.sleep(0.15); ctypes.windll.user32.keybd_event(0x41, 0, 2, 0)   # a different key: must be ignored
    time.sleep(0.2)
    ctypes.windll.user32.keybd_event(0x77, 0, 0, 0); time.sleep(0.3); ctypes.windll.user32.keybd_event(0x77, 0, 2, 0)
    time.sleep(0.4); kp.kill()
    lines = kp.communicate()[0].decode("ascii", "replace").split()
    print({"label": "ptt_key", "lines": lines}, flush=True)
    key_ok = lines == ["ready", "1", "0"]
player.kill(); bystander.kill()

ok1 = a["mode"] == 1 and a["peak"] > 2000
ok2 = b["mode"] == 1 and b["peak"] < 200
ok3 = c["mode"] == 2 and c["peak"] > 2000
print("RESULT process-loopback hears system audio: %s" % ("PASS" if ok1 else "FAIL"))
print("RESULT process-loopback leaves out its target app: %s" % ("PASS" if ok2 else "FAIL"))
print("RESULT device-loopback fallback hears system audio: %s" % ("PASS" if ok3 else "FAIL"))
if app_ok is not None:
    print("RESULT the packaged Fufcord app launches the helper and hears system audio: %s" % ("PASS" if app_ok else "FAIL"))
if key_ok is not None:
    print("RESULT push-to-talk helper sees its key go down and up, ignores other keys: %s" % ("PASS" if key_ok else "FAIL"))
sys.exit(0 if (ok1 and ok2 and ok3 and app_ok is not False) else 1)
