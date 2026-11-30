import asyncio, json, base64, sys, urllib.request

async def call(ws, mid, method, params=None, timeout=25):
    await ws.send(json.dumps({"id": mid, "method": method, "params": params or {}}))
    while True:
        m = json.loads(await asyncio.wait_for(ws.recv(), timeout))
        if m.get("id") == mid:
            return m

async def one(i, p, prefix):
    import websockets
    async with websockets.connect(p["webSocketDebuggerUrl"], max_size=30_000_000) as ws:
        r = await call(ws, 1, "Runtime.evaluate", {"expression":
            "JSON.stringify({ready:document.readyState,vis:document.visibilityState,loc:location.href,"
            "len:(document.body?document.body.innerText.length:-1),title:document.title})",
            "returnByValue": True})
        st = r.get("result", {}).get("result", {}).get("value")
        print(i, st, flush=True)
        try:
            s = await call(ws, 2, "Page.captureScreenshot", {"format": "png"}, 20)
            d = s.get("result", {}).get("data")
            if d:
                open(f"{prefix}{i}.png", "wb").write(base64.b64decode(d))
                print("   saved", f"{prefix}{i}.png", len(d), flush=True)
            else:
                print("   shot empty", json.dumps(s)[:200], flush=True)
        except Exception as e:
            print("   shot err", type(e).__name__, flush=True)

async def main(prefix):
    pages = json.load(urllib.request.urlopen("http://127.0.0.1:9222/json/list"))
    for i, p in enumerate(pages):
        try:
            await one(i, p, prefix)
        except Exception as e:
            print(i, "fail", type(e).__name__, p.get("url"), flush=True)

asyncio.run(main(sys.argv[1] if len(sys.argv) > 1 else "_pg"))
