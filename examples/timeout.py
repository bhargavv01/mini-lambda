import time


def handler(event):
    """Sleeps longer than the default time limit of 3 seconds, so it ends in a TIMEOUT."""
    time.sleep(event.get("seconds", 10))
    return "finished"
