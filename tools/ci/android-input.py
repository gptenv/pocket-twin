"""Exercise the real runtime input packet handler and Android input command builder."""
import ast
import io
import json
import queue
import socket
import struct
import threading
import time
from pathlib import Path

source = Path("app/src/main/assets/vm.py").read_text()
tree = ast.parse(source)
names = {"KEY_CODES", "ANDROID_CODES", "MODIFIERS", "AndroidInput", "receive", "respond", "touch_session"}
body = [n for n in tree.body if getattr(n, "name", None) in names or
        isinstance(n, ast.Assign) and any(isinstance(t, ast.Name) and t.id in names for t in n.targets)]
namespace = dict(globals(), width=480, height=854, log=io.StringIO(),
                 touch_available=False, keyboard_available=False, touch_lock=threading.Lock(),
                 input_stats=dict(touch=0, mouse=0, keys=0, adb_ok=0, adb_failed=0))
exec(compile(ast.Module(body=body, type_ignores=[]), "vm.py", "exec"), namespace)
cls = namespace["AndroidInput"]
bridge = cls.__new__(cls)
bridge.online = True
bridge.size = (480, 854)
bridge.jobs = queue.Queue(64)
namespace["bridge"] = bridge
a,b = socket.socketpair()
a.settimeout(2)
def run():
    try:
        namespace["touch_session"](b)
    except EOFError:
        pass
    finally:
        b.close()
thread = threading.Thread(target=run, daemon=True)
thread.start()
assert namespace["receive"](a, 4) == b"OK\n2"
def send(packet):
    a.sendall(packet)
    assert namespace["receive"](a, 1) == b"1"
def mouse(mask, x, y, wheel=0):
    send(struct.pack(">BBHHb", 17, mask, x, y, wheel))
send(struct.pack(">BHH", 20, 480, 854))
mouse(1, 16384, 16384)
mouse(0, 16384, 16384)
assert bridge.jobs.get_nowait() == ("touchscreen", "tap", "240", "427")
mouse(1, 100, 200)
mouse(1, 1000, 2000)
mouse(0, 21000, 25000)
swipe = bridge.jobs.get_nowait()
assert swipe[:6] == ("touchscreen", "swipe", "1", "5", "307", "651"), swipe
mouse(4, 1, 1)
mouse(0, 1, 1)
assert bridge.jobs.get_nowait() == ("keyevent", "KEYCODE_BACK")
send(struct.pack(">BHH", 20, 854, 480))
mouse(1, 32767, 32767)
mouse(0, 32767, 32767)
assert bridge.jobs.get_nowait() == ("touchscreen", "tap", "853", "479")
events = b"".join(struct.pack(">BBHI", 4, down, 0, symbol)
                  for down, symbol in ((1, 0xffe3), (1, ord("a")), (0, ord("a")), (0, 0xffe3)))
send(struct.pack(">BH", 18, 4) + events)
assert bridge.jobs.get_nowait() == ("keycombination", "KEYCODE_CTRL_LEFT", "KEYCODE_A")
send(b"\x0c")
assert bridge.jobs.get_nowait() == ("keyevent", "KEYCODE_HOME")
assert bridge.jobs.empty()
a.close()
thread.join(2)
assert not thread.is_alive()
assert namespace["input_stats"]["mouse"] == 8, namespace["input_stats"]
print("Android tap, swipe, mouse button, rotation, keyboard combination and navigation packet tests passed.")

# QEMU can accept a socket connection before Android is listening. Verify
# the runtime retries only the private offline target, never an auth prompt.
from types import SimpleNamespace

class Clock:
    def __init__(self):
        self.now = 0
    def monotonic(self):
        return self.now
    def is_set(self):
        return self.now >= 40
    def wait(self, delay):
        self.now += delay
        if self.now >= 8:
            namespace["phase"] = b"D"
        return self.is_set()
    def sleep(self, delay):
        self.now += delay

for error in ("device offline", "device unauthorized"):
    clock = Clock()
    namespace.update(time=clock, phase=b"F")
    reconnects = []
    def call(op, *args, guest=True):
        assert clock.now >= 8
        if op == "disconnect":
            assert not guest and args == (bridge.target,)
            reconnects.append(clock.now)
        return SimpleNamespace(returncode=1, stdout="", stderr=error if op == "get-state" else "")
    bridge.target = "localfilesystem:test"
    bridge.call = call
    bridge.closed = clock
    bridge.online = False
    bridge.connect()
    if error == "device offline":
        assert reconnects == [20, 39], reconnects
    else:
        assert not reconnects and "authorization needed" in bridge.state
print("Deferred Android input startup, offline retry and authorization handling passed.")
