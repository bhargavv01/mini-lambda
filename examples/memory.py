def handler(event):
    """Uses as many MB as asked for. More than the function's limit ends in OUT_OF_MEMORY."""
    data = bytearray(event.get("mb", 500) * 1024 * 1024)
    return f"used {len(data) // (1024 * 1024)} MB"
