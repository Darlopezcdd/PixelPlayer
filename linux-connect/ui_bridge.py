#!/usr/bin/env python3
"""Lightweight stdin/stdout JSON bridge between Quickshell QML and ws://127.0.0.1:47892/ui."""
from __future__ import annotations

import asyncio
import sys

import aiohttp


async def main() -> None:
    url = "ws://127.0.0.1:47892/ui"
    loop = asyncio.get_running_loop()
    stdin_queue: asyncio.Queue[str] = asyncio.Queue()

    def _on_stdin() -> None:
        line = sys.stdin.readline()
        if not line:
            stdin_queue.put_nowait("__EOF__")
            return
        stripped = line.strip()
        if stripped:
            stdin_queue.put_nowait(stripped)

    loop.add_reader(sys.stdin.fileno(), _on_stdin)

    while True:
        try:
            async with aiohttp.ClientSession() as session:
                async with session.ws_connect(url, heartbeat=25.0) as ws:

                    async def _reader() -> None:
                        async for msg in ws:
                            if msg.type == aiohttp.WSMsgType.TEXT:
                                sys.stdout.write(msg.data + "\n")
                                sys.stdout.flush()
                            elif msg.type in (aiohttp.WSMsgType.CLOSE, aiohttp.WSMsgType.ERROR):
                                break

                    async def _writer() -> None:
                        while True:
                            line = await stdin_queue.get()
                            if line == "__EOF__":
                                await ws.close()
                                return
                            await ws.send_str(line)

                    reader_task = asyncio.create_task(_reader())
                    writer_task = asyncio.create_task(_writer())
                    done, pending = await asyncio.wait(
                        {reader_task, writer_task}, return_when=asyncio.FIRST_COMPLETED
                    )
                    for task in pending:
                        task.cancel()
                    if writer_task in done and stdin_queue.empty():
                        return
        except Exception:
            await asyncio.sleep(2.0)


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass
