#!/usr/bin/env python3
"""Inspect a pasted token or import the live intake's protected credential."""

import os
import re
import resource
import secrets
import select
import stat
import sys
import termios
import time
import tty


LIMIT = 4096
EMAIL_LIMIT = 254
CREDENTIAL = "jira-read.token"
PASTE_START = b"\x1b[200~"
PASTE_END = b"\x1b[201~"
BEARER = rb"[A-Za-z0-9._~+/-]+=*"
SERVICE_EMAIL = rb"[A-Za-z0-9._+-]+@serviceaccount\.atlassian\.com"


def classify(value):
    if not 0 < len(value) <= LIMIT:
        return "EMPTY_OR_TOO_LONG"
    if any(byte < 0x20 or byte >= 0x7f for byte in value):
        return "CONTROL_OR_NON_ASCII"
    if re.search(rb"[^A-Za-z0-9._~+/=-]", value):
        return "OTHER_PRINTABLE_CHARACTER"
    if not re.fullmatch(BEARER, value):
        return "PADDING_PLACEMENT"
    if value.endswith(b"==="):
        return "TRAILING_PADDING_LIMIT"
    return "SHAPE_OK"


def read_paste(terminal, value):
    deadline = time.monotonic() + 60

    def next_byte():
        remaining = deadline - time.monotonic()
        if remaining <= 0 or not select.select([terminal], [], [], remaining)[0]:
            raise TimeoutError
        return os.read(terminal, 1)

    for expected in PASTE_START:
        if next_byte() != bytes([expected]):
            # Keep echo off while draining an unframed paste from an unsupported terminal.
            while (remaining := deadline - time.monotonic()) > 0:
                if not select.select([terminal], [], [], remaining)[0] or not os.read(terminal, LIMIT):
                    break
            raise TimeoutError

    trailer = bytearray()
    try:
        while (byte := next_byte()):
            trailer.extend(byte)
            if len(trailer) > len(PASTE_END):
                if len(value) <= LIMIT:
                    value.append(trailer[0])
                del trailer[0]
            if trailer == PASTE_END:
                return
        raise TimeoutError
    finally:
        trailer[:] = b"\0" * len(trailer)


def hidden_paste(prompt, value):
    terminal = os.open("/dev/tty", os.O_RDWR | os.O_NOCTTY)
    try:
        previous = termios.tcgetattr(terminal)
        tty.setraw(terminal)
        try:
            os.write(terminal, b"\x1b[?2004h" + prompt + b" Input hidden. Do not press Enter.\r\n")
            read_paste(terminal, value)
        finally:
            try:
                os.write(terminal, b"\x1b[?2004l")
            finally:
                termios.tcsetattr(terminal, termios.TCSAFLUSH, previous)
    finally:
        os.close(terminal)


def import_credential(directory):
    parent = os.open(directory, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    email = bytearray()
    token = bytearray()
    try:
        attrs = os.fstat(parent)
        if (attrs.st_uid, attrs.st_gid, stat.S_IMODE(attrs.st_mode)) != (os.geteuid(), os.getegid(), 0o700):
            raise ValueError
        try:
            os.stat(CREDENTIAL, dir_fd=parent, follow_symlinks=False)
        except FileNotFoundError:
            pass
        else:
            raise FileExistsError

        hidden_paste(b"Paste the dedicated Atlassian service-account email.", email)
        if len(email) > EMAIL_LIMIT or not re.fullmatch(SERVICE_EMAIL, email):
            raise ValueError
        hidden_paste(b"Paste its scoped API token.", token)
        if len(token) > LIMIT or not re.fullmatch(rb"[\x21-\x7e]+", token):
            raise ValueError

        staged = ".jira-read." + secrets.token_hex(16)
        descriptor = os.open(staged, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o400, dir_fd=parent)
        try:
            with os.fdopen(descriptor, "wb") as output:
                output.write(email)
                output.write(b":")
                output.write(token)
                output.flush()
                os.fsync(output.fileno())
            os.link(staged, CREDENTIAL, src_dir_fd=parent, dst_dir_fd=parent, follow_symlinks=False)
        finally:
            os.unlink(staged, dir_fd=parent)
    finally:
        os.close(parent)
        email[:] = b"\0" * len(email)
        token[:] = b"\0" * len(token)


def main():
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    if len(sys.argv) == 3 and sys.argv[1] == "--import":
        try:
            import_credential(sys.argv[2])
        except (OSError, termios.error, ValueError):
            sys.exit("STOP: private Jira credential import failed")
        return
    if len(sys.argv) != 1:
        sys.exit("Expected no arguments or --import DIRECTORY")

    value = bytearray()
    try:
        hidden_paste(b"Paste the token once.", value)
        result = classify(value)
    except TimeoutError:
        result = "NO_BRACKETED_PASTE"
    except (OSError, termios.error):
        result = "TERMINAL_UNAVAILABLE"
    finally:
        value[:] = b"\0" * len(value)
    print(result)


if __name__ == "__main__":
    main()
