#!/usr/local/bin/python3
"""Disconnected fixture only. Emulates the prompt child and runs the real Node oracle."""

import os
from pathlib import Path
import subprocess
import sys

args = sys.argv[1:]
assert os.getuid() == 993 and Path("/.dockerenv").is_file()
assert {"--disable-userns", "--clearenv", "--unshare-all", "--ro-bind"} <= set(args)
if args[-1] in ("investigation", "planning", "implementation"):
    assert "DUMMY_ONLY" in Path(args[args.index("/issue.txt")-1]).read_text()
    print("DUMMY_ONLY controlled pricing prompt for " + args[-1])
else:
    assert args[-1] == "/oracle.mjs"
    root=Path("/opt/asep/vn-t16-recovery")
    fs=root/"node/rootfs"
    assert str(fs) in args
    source=Path(args[args.index("/candidate/pricing.js")-1]).read_bytes()
    assert 0 < len(source) <= 4096
    out=Path("/candidate/pricing.js")
    with out.open("xb") as stream:
        stream.write(source)
    try:
        cmd=[str(fs/"lib/ld-musl-x86_64.so.1"),"--library-path",f"{fs}/lib:{fs}/usr/lib",
             str(fs/"usr/local/bin/node"),"--no-warnings","--experimental-vm-modules",str(root/"pricing-oracle.mjs")]
        sys.exit(subprocess.run(cmd,env={},check=False).returncode)
    finally:
        out.unlink()
