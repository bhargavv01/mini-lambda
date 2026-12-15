def handler(event):
    """Receives the JSON request body as `event` and returns something JSON-serialisable."""
    name = event.get("name", "world")
    print(f"greeting {name}")
    return {"message": f"Hello, {name}!"}
