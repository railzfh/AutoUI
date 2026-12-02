"""Run the live furnace regression in an explicitly marked, isolated Minecraft instance."""

import argparse
import math
import re
import runpy
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MARKER = {"x": 2, "y": 300, "z": 0}
PHRASE = "AutoUI MCP smoke fixture"
Y = 300
ITEM = re.compile(r'count:(\d+),id:"minecraft:([a-z_]+)"')


class Smoke:
    def __init__(self, client):
        self.client = client

    def raw(self, name, **args):
        return self.client.request("tools/call", {"name": "minecraft_" + name, "arguments": args})

    def call(self, name, *, allow=(), **args):
        result = self.raw(name, **args)
        data = result.get("structuredContent", {})
        if result.get("isError") and data.get("code") not in allow:
            raise RuntimeError(f"{name}: {data.get('code', 'ERROR')} {data.get('message', '')}")
        return data

    def wait(self, ticks):
        self.call("wait_ticks", ticks=ticks)

    def nbt(self, **position):
        data = self.call("query_server_nbt", kind="block", **position)
        require(data.get("serverConfirmed") and data.get("hasData"), f"No server NBT at {position}")
        return data["snbt"]

    def items(self, x):
        counts = {}
        for amount, name in ITEM.findall(self.nbt(x=x, y=Y, z=0)):
            counts[name] = counts.get(name, 0) + int(amount)
        return counts

    def require_fixture(self):
        s = self.call("status")
        require(s.get("inWorld") and s.get("integratedServer"), "Open a local singleplayer fixture first")
        require(s.get("world", {}).get("dimension") == "minecraft:overworld", "Expected the overworld")
        require(s.get("player", {}).get("gameMode") == "creative", "The fixture requires creative and commands")
        require(not s.get("screen", {}).get("open"), "Close the current screen before running the fixture")
        marker = self.call("query_server_nbt", kind="block", **MARKER)
        require(marker.get("serverConfirmed") and marker.get("hasData") and PHRASE in marker.get("snbt", ""),
                "Safety marker is missing; no changes were made")

    def command(self, command):
        self.call("command", command=command)
        self.wait(5)

    def key(self, binding, changes_screen=False):
        self.call("press_keys", keys=["key.autoui." + binding], ticks=2,
                  allow=("INPUT_CONTEXT_CHANGED",) if changes_screen else ())
        self.wait(7)

    def screen(self):
        return self.call("screen")

    def widget(self, label, *, active=True):
        return next((w for w in self.screen().get("widgets", [])
                     if w["message"] == label and w["visible"] and w["active"] == active), None)

    def click(self, label):
        w = self.widget(label)
        require(w, f"Expected active widget: {label}")
        self.call("gui_click", x=w["x"] + w["width"] / 2, y=w["y"] + w["height"] / 2)
        self.wait(12)

    def open_console(self):
        self.key("open", changes_screen=True)
        require(self.screen().get("class", "").endswith("LiveLineScreen"), "F8 did not open the real controller")

    def close_screen(self):
        if self.screen().get("open"):
            self.call("close_screen")

    def open_canvas(self):
        self.click("Live canvas")
        require(self.screen().get("title") == "Live canvas", "Live canvas did not open")

    def canvas_click(self, point, button=0):
        state = self.screen()
        x, y = point
        require(state.get("title") == "Live canvas" and math.isfinite(x) and math.isfinite(y)
                and 0 <= x < state["guiWidth"] and 0 <= y < state["guiHeight"], "Invalid live canvas point")
        self.call("gui_click", x=x, y=y, button=button)
        self.wait(8)

    def connect_route(self, source, destination):
        self.canvas_click(source)
        self.canvas_click(destination)

    def pause(self):
        self.close_screen()
        self.open_console()
        if self.widget("Pause transfer"):
            self.click("Pause transfer")
        self.close_screen()

    def aim(self, x):
        self.command(f"tp @s {x + 0.5} {Y} 2.35 180 33")
        expect = {"x": x, "y": Y, "z": 0}
        for _ in range(6):
            if self.call("target").get("blockPosition") == expect:
                return
            self.wait(4)
        raise RuntimeError(f"Player is not targeting {expect} after the teleport")

    def seed(self):
        self.command("fill -4 299 -4 24 299 6 minecraft:stone")
        # Replace even if the same block was already present, so no old inventory survives.
        blocks = {
            0: 'minecraft:chest{Items:[{Slot:0b,id:"minecraft:raw_iron",count:1},'
               '{Slot:1b,id:"minecraft:stick",count:8}]}',
            10: 'minecraft:furnace{Items:[{Slot:1b,id:"minecraft:coal",count:2},'
                '{Slot:2b,id:"minecraft:iron_ingot",count:1}]}',
            20: 'minecraft:chest{Items:[' + ",".join(
                f'{{Slot:{i}b,id:"minecraft:cobblestone",count:64}}' for i in range(27)) + "]}",
        }
        for x, state in blocks.items():
            self.command(f"setblock {x} {Y} 0 minecraft:air")
            self.command(f"setblock {x} {Y} 0 {state}")
        require(self.items(0) == {"raw_iron": 1, "stick": 8}, "Input fixture was not populated")
        require(self.items(10) == {"coal": 2, "iron_ingot": 1}, "Furnace fixture was not populated")
        require(self.items(20) == {"cobblestone": 27 * 64}, "Output fixture was not filled")

    def exercise_routing(self, points):
        source, furnace, target, cable = points
        self.pause()
        self.seed()
        self.open_console()
        self.click("Start transfer")
        self.open_canvas()
        self.canvas_click(cable, button=1)
        self.close_screen()
        self.open_console()
        require(self.widget("Start transfer", active=False), "Disconnect did not disable start")
        self.close_screen()
        self.command(f"setblock 20 {Y} 0 minecraft:air")
        self.command(f"setblock 20 {Y} 0 minecraft:chest")
        self.wait(30)
        require(self.items(20) == {} and self.items(0) == {"raw_iron": 1, "stick": 8},
                "Disconnected route moved items")
        self.open_console()
        self.open_canvas()
        self.connect_route(source, target)
        self.close_screen()
        self.wait(30)
        require(self.items(20) == {}, "Reconnecting started transport without approval in the console")
        self.open_console()
        self.click("Start transfer")
        self.wait(48)
        require(self.items(20) == {"raw_iron": 1, "stick": 8} and self.items(0) == {},
                "The direct route did not deliver unprocessed items")
        require(self.items(10) == {"iron_ingot": 1, "coal": 2}, "The direct route touched the furnace")
        self.open_canvas()
        self.connect_route(source, furnace)
        self.close_screen()
        self.command(f"item replace block 0 {Y} 0 container.0 with minecraft:raw_iron")
        self.wait(30)
        require(self.items(0) == {"raw_iron": 1} and self.items(10) == {"iron_ingot": 1, "coal": 2},
                "Changing a running route did not pause it")
        self.open_console()
        self.click("Start transfer")
        self.wait(140)
        self.wait(140)
        require(self.items(20) == {"raw_iron": 1, "stick": 8, "iron_ingot": 2},
                "The restored furnace route did not deliver the expected products")
        require(self.items(10) == {"coal": 1} and self.items(0) == {}, "Unexpected inventory after furnace routing")
        print("PASS: real canvas disconnect, direct bypass, pause on reroute, and restored furnace routing")

    def run(self, capture, save_screenshot, route_points):
        self.require_fixture()
        self.open_console()
        try:
            require(self.widget("Live canvas"), "Select English (US) and confirm that the live canvas is available")
        finally:
            self.close_screen()
        try:
            self.pause()
            self.seed()
            for x, binding in ((0, "bind_source"), (10, "bind_machine"), (20, "bind_target")):
                self.aim(x)
                self.key(binding)
            self.open_console()
            require(self.widget("Unbind furnace"), "F9 binding was rejected")
            if route_points:
                self.open_canvas()
                self.connect_route(*route_points[:2])
                self.close_screen()
                self.open_console()
            self.click("Start transfer")
            self.wait(30)
            require(self.items(0) == {"raw_iron": 1, "stick": 8}, "Feed did not hold while output was blocked")
            require(self.items(10) == {"coal": 2, "iron_ingot": 1}, "Blocked furnace lost inventory")
            self.open_canvas()
            if capture:
                save_screenshot(self.raw("screenshot", maxWidth=1280), capture)
            self.close_screen()
            self.command(f"item replace block 20 {Y} 0 container.0 with minecraft:air")
            self.wait(140)
            self.wait(140)
            require(self.items(20) == {"cobblestone": 26 * 64, "iron_ingot": 2},
                    "Expected the buffered and newly smelted ingots")
            require(self.items(10) == {"coal": 1} and self.items(0) == {"stick": 8},
                    "Fuel or unrelated items were moved")
            print("PASS: hotkeys, real furnace and chest transfer, backpressure, recovery, and live canvas")
            if route_points:
                self.exercise_routing(route_points)
        finally:
            try:
                self.pause()
            finally:
                self.call("release_inputs")


def require(value, message):
    if not value:
        raise RuntimeError(message)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--helper", type=Path, required=True,
                        help="Path to the Minecraft MCP skill's bundled scripts/mcp-client.py")
    parser.add_argument("--capture", type=Path)
    parser.add_argument("--route-points", type=float, nargs=8,
                        metavar=("SX", "SY", "FX", "FY", "TX", "TY", "CX", "CY"),
                        help="Alpha.9+ GUI coordinates: input output-port, furnace input-port, output input-port, furnace cable")
    args = parser.parse_args()
    config = args.config.resolve(strict=True)
    require(config.name == "mcptest.json" and config.parent.name == "config"
            and config.is_relative_to(ROOT / "run"), "Use a test configuration under this project's run/ directory")
    if args.capture:
        require(not args.capture.exists(), "Choose a new screenshot destination")
    coordinates = args.route_points
    if coordinates is not None:
        require(all(math.isfinite(value) and value >= 0 for value in coordinates), "Route points must be finite and nonnegative")
    route_points = list(zip(coordinates[::2], coordinates[1::2])) if coordinates else None
    helper = runpy.run_path(str(args.helper.resolve(strict=True)))
    client = helper["MinecraftClient"](config)
    try:
        client.initialize()
        Smoke(client).run(args.capture, helper["save_screenshot"], route_points)
    finally:
        client.close()


if __name__ == "__main__":
    main()
