"""Runs inside every function container and calls the user's handler.

The user's file is imported ONCE, when the container starts. Each invocation then only calls
the handler, which is why a reused ("warm") container answers faster than a new one.

The agent listens on 127.0.0.1. The container has no network, so the only way to reach the agent
is from inside the container: the platform uses `docker exec` to run bridge.py there.
"""
import importlib
import io
import json
import os
import sys
import traceback
from http.server import BaseHTTPRequestHandler, HTTPServer

PORT = 9000
CODE_DIR = "/function"  # the uploaded code is mounted here, read-only
MAX_LOG_CHARS = 64 * 1024
MAX_RESULT_CHARS = 1024 * 1024


class LogBuffer(io.TextIOBase):
    """Collects everything the user prints.

    It replaces sys.stdout and sys.stderr once, for the whole life of the process. Replacing them
    for each invocation would lose output from Python's logging module, which keeps using the
    stderr it found when it was set up (usually during the import).
    """

    def __init__(self):
        self.clear()

    def clear(self):
        self.parts = []
        self.remaining = MAX_LOG_CHARS
        self.truncated = False

    def write(self, text):
        # Limited, so that a function printing in a loop cannot fill the memory.
        kept = text[:self.remaining]
        if kept:
            self.parts.append(kept)
            self.remaining -= len(kept)
        if len(kept) < len(text):
            self.truncated = True
        return len(text)

    def take(self):
        """Returns the collected text and starts again with an empty buffer."""
        text = "".join(self.parts) + ("\n[logs truncated]" if self.truncated else "")
        self.clear()
        return text


def describe(error):
    """The traceback as text, without its first entry, which is the agent itself."""
    return "".join(traceback.format_exception(type(error), error, error.__traceback__.tb_next))


def load_handler():
    sys.path.insert(0, CODE_DIR)
    module = importlib.import_module("function")  # runs the user's function.py
    name = os.environ["HANDLER"]
    handler = getattr(module, name, None)
    if not callable(handler):
        raise LookupError(f"The uploaded file has no function called '{name}'")
    return handler


logs = LogBuffer()
user_handler = None
load_error = None


def invoke(body):
    """Calls the handler. Returns the response as JSON text: {result, logs, error, loaded}.

    `loaded` is false if the user's code could not be imported. Such a container will never work,
    so the platform must not keep it.
    """
    result, error = "null", load_error
    if error is None:
        try:
            # allow_nan=False because NaN and Infinity are not valid JSON.
            result = json.dumps(user_handler(json.loads(body)), allow_nan=False)
            if len(result) > MAX_RESULT_CHARS:
                result, error = "null", f"The result is larger than {MAX_RESULT_CHARS} characters"
        except BaseException as e:  # BaseException also covers sys.exit()
            error = describe(e)
    # `result` is already JSON, so it is inserted as it is rather than encoded twice.
    return (f'{{"result": {result}, "logs": {json.dumps(logs.take())}, "error": {json.dumps(error)}, '
            f'"loaded": {json.dumps(load_error is None)}}}')


class AgentRequestHandler(BaseHTTPRequestHandler):

    def do_POST(self):
        if self.path != "/invoke":
            self.send_error(404)
            return
        body = self.rfile.read(int(self.headers["Content-Length"]))
        response = invoke(body).encode()
        self.send_response(200)
        self.send_header("Content-Length", str(len(response)))
        self.end_headers()
        self.wfile.write(response)

    def log_message(self, *args):
        pass  # HTTPServer would otherwise print each request into the user's logs


if __name__ == "__main__":
    sys.stdout = sys.stderr = logs
    try:
        user_handler = load_handler()
    except BaseException as e:
        # Keep running, so that the invocation can report what is wrong with the code.
        load_error = describe(e)
    # The port opens only now, after the import. "The port is open" therefore means "ready".
    # HTTPServer handles one request at a time, which is right: one container, one invocation.
    HTTPServer(("127.0.0.1", PORT), AgentRequestHandler).serve_forever()
