"""Connects the platform to the agent.

The container has no network, so the platform cannot open a connection to the agent. Instead it
starts this script with `docker exec` and talks to it through stdin and stdout:

    platform --stdin--> bridge.py --HTTP on 127.0.0.1--> agent.py
    platform <-stdout-- bridge.py <--------------------- agent.py

It runs as long as the container does and handles one invocation after the other, because starting
a new process for every invocation is slow.

Protocol: everything is one line of text. First the script prints "ready", and then every line of
JSON it reads is answered with exactly one line of JSON.
"""
import socket  # a plain socket, because importing Python's HTTP client is slow
import sys
import time

AGENT_ADDRESS = ("127.0.0.1", 9000)


def wait_until_agent_is_ready():
    # The agent opens its port after importing the user's code. There is no time limit here:
    # the platform has its own, and kills the whole container when it is exceeded.
    while True:
        try:
            socket.create_connection(AGENT_ADDRESS).close()
            return
        except ConnectionRefusedError:
            time.sleep(0.01)


def call_agent(body):
    with socket.create_connection(AGENT_ADDRESS) as connection:
        connection.sendall(b"POST /invoke HTTP/1.0\r\nContent-Length: %d\r\n\r\n" % len(body) + body)
        # With HTTP/1.0 the server closes the connection after the response, so read to the end.
        with connection.makefile("rb") as stream:
            response = stream.read()
    _headers, _, response_body = response.partition(b"\r\n\r\n")
    return response_body


def send(line):
    sys.stdout.buffer.write(line + b"\n")
    sys.stdout.buffer.flush()  # otherwise the line could wait in Python's buffer


wait_until_agent_is_ready()
send(b"ready")
for request in sys.stdin.buffer:
    response = call_agent(request)
    if not response:
        sys.exit("the agent died")  # the platform sees the closed stream and reports a crash
    send(response)
