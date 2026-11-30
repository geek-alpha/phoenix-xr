import asyncio, json, base64, sys, urllib.request

async def call(ws, mid, method, params=None, timeout=15):
    await ws.send(json.dumps({"id": mid, "method": method, "params": params or {}}))
    while True:
        m = json.loads(await asyncio.wait_for(ws.recv(), timeout))
        if m.get("id") == mid:
            return m


async def main(idx, out):
    import websockets
    pages = json.load(urllib.request.urlopen("http://127.0.0.1:9222/json/list"))
    for i, p in enumerate(pages):
        print(i, p["title"][:28], p["url"], p["description"][:80])
    p = pages[idx]
    async with websockets.connect(p["webSocketDebuggerUrl"], max_size=30_000_000) as ws:
        r = await call(ws, 1, "Runtime.evaluate", {"expression":
            "JSON.stringify({len:(document.body?document.body.innerText.length:-1),"
            "html:document.documentElement.outerHTML.length,"
            "vis:document.visibilityState,"
            "w:innerWidth,h:innerHeight,"
            "bg:getComputedStyle(document.body).backgroundColor,"
            "sheets:document.styleSheets.length,"
            "imgs:document.images.length,"
            "h1:(document.querySelector('h1')||{}).innerText||''})", "returnByValue": True})
        print("STATE:", r.get("result", {}).get("result", {}).get("value"))
        try:
            s = await call(ws, 2, "Page.captureScreenshot", {"format": "png"}, 25)
            d = s.get("result", {}).get("data")
            if d:
                open(out, "wb").write(base64.b64decode(d))
                print("saved", out, len(d))
            else:
                print("shot failed:", json.dumps(s)[:300])
        except Exception as e:
            print("shot timeout/err:", type(e).__name__)


asyncio.run(main(int(sys.argv[1]) if len(sys.argv) > 1 else 0,
                 sys.argv[2] if len(sys.argv) > 2 else "_cdp.png"))
