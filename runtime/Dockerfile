# The image every function container is started from.
# Build it with: docker build -t mini-lambda-runtime runtime
FROM python:3.12-slim

# User code must not run as root: if it ever escaped the container, it would be
# an unprivileged user on the host as well.
RUN useradd --uid 1000 --no-create-home --shell /usr/sbin/nologin function

# Owned by root, so user code cannot modify the agent.
COPY agent.py bridge.py /agent/

USER 1000:1000

# The list form starts Python directly, without a shell in between.
# -B: do not write .pyc files (the file system is read-only anyway).
CMD ["python", "-B", "/agent/agent.py"]
