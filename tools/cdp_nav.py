import asyncio, json, sys, urllib.request

async def call(ws, mid, method, params=None, timeout=20):
    await ws.send(json.dumps({"id": mid, "method": method, "params": params or {}}))
    while True:
        m = json.loads(await asyncio.wait_for(ws.recv(), timeout))
        if m.get("id") == mid:
            return m

async def main(idx, url):
    import websockets
    pages = json.load(urllib.request.urlopen("http://127.0.0.1:9222/json/list"))
    p = pages[idx]
    print("page:", p["url"], p["description"][:70])
    async with websockets.connect(p["webSocketDebuggerUrl"], max_size=10_000_000) as ws:
        r = await call(ws, 1, "Runtime.evaluate", {"expression":
            "JSON.stringify({ready:document.readyState, html:document.documentElement.outerHTML.slice(0,120), loc:location.href})",
            "returnByValue": True})
        print("BEFORE:", r.get("result", {}).get("result", {}).get("value"))
        n = await call(ws, 2, "Page.navigate", {"url": url}, 40)
        print("NAVIGATE:", json.dumps(n)[:400])
        await asyncio.sleep(4)
        r = await call(ws, 3, "Runtime.evaluate", {"expression":
            "JSON.stringify({ready:document.readyState, len:(document.body?document.body.innerText.length:-1),"
            "title:document.title, loc:location.href})", "returnByValue": True})
        print("AFTER:", r.get("result", {}).get("result", {}).get("value"))

asyncio.run(main(int(sys.argv[1]), sys.argv[2]))
