"""Check boot progress without launching a VM or retaining serial output."""
import ast
import io
from pathlib import Path
import socket
import time

tree = ast.parse(Path("app/src/main/assets/vm.py").read_text())
tree.body = [n for n in tree.body if
             (isinstance(n, ast.FunctionDef) and n.name == "watch_boot") or
             (isinstance(n, ast.Assign) and isinstance(n.targets[0], ast.Name)
              and n.targets[0].id in {"PHASE_LABELS", "phase", "boot_origin"})]
log = io.StringIO()
exec(compile(tree, "vm.py", "exec"))
for marker, expected in [
        (b"Linux version test", b"K"),
        (b"init: init first stage started", b"I"),
        (b"apexd: Decompressing/system/apex/example", b"A"),
        (b"init: starting service 'zygote'", b"Z"),
        (b"init: starting service 'surfaceflinger'", b"G"),
        (b"init: starting service 'artd'", b"C"),
        (b"init: starting service 'idmap2d'", b"U"),
        (b"init: processing action (sys.boot_completed=1)", b"D"),
        (b"Kernel panic - not syncing", b"P")]:
    reader, writer = socket.socketpair()
    with writer:
        writer.sendall(marker + b" PRIVATE-SERIAL-DATA\\n")
    watch_boot(reader)
    assert phase == expected, (marker, phase)
    assert log.getvalue().rstrip().endswith(PHASE_LABELS[expected])
assert "PRIVATE-SERIAL-DATA" not in log.getvalue()
print("Boot milestones, panic reporting and serial log privacy passed.")
