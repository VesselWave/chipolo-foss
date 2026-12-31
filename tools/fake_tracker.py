#!/usr/bin/env -S uv run --script
# /// script
# requires-python = ">=3.10"
# dependencies = ["bumble==0.0.236", "grpcio", "protobuf"]
# ///
"""A Chipolo ONE for the Android emulator, so the app can be tried without hardware.

It speaks the protocol in docs/PROTOCOL.md over the emulator's virtual Bluetooth (netsim):

    uv run tools/fake_tracker.py                       # an unowned V3 tracker
    uv run tools/fake_tracker.py --owned               # belongs to another app: asks for a double-press
    uv run tools/fake_tracker.py --v4 --key <32 hex>   # has a fixed key

While it runs, send it commands, one per line:

    echo away | nc -w1 localhost 9870

    press       double-press: rings the phone, or confirms a change of owner
    away, near  go out of range and come back
    battery N   report battery reading N
    quiet       stop ringing by itself
    slow N      take N seconds to answer ring and stop from now on (over 15 is too late for the app)
    refuse      refuse ring and stop from now on ("accept" undoes it)
    lock        refuse new owners from now on
    status      report the state
"""
import argparse
import asyncio
import secrets
import zlib

from bumble.att import ATT_Error, ATT_UNLIKELY_ERROR_ERROR
from bumble.core import UUID, AdvertisingData
from bumble.device import Device
from bumble.gatt import Characteristic, CharacteristicValue, Service
from bumble.hci import Address, OwnAddressType
from bumble.transport import open_transport

CONNECTED, CONNECTED_RESET, KEY_ACCEPTED, WAITING_FOR_KEY, PAIRED = 1, 2, 4, 5, 6
WAITING_FOR_PRESS, OWNER_CHANGED, SOUND_ENDED, SOUND_STARTED = 7, 8, 0x10, 0x11
KEY_REJECTED, LOCKED, PRESS_TIMED_OUT = 0xE1, 0xE2, 0xE5
SOUND, BATTERY, FIRMWARE, HARDWARE, READ = 0x05, 0x07, 0x0A, 0x0B, 0xFF
UNPAIR, V4_UNPAIR, DROP = 0xFE, 0xFA, 0xFF


def hlv(handle: int, value: bytes) -> bytes:
    return bytes([handle, len(value)]) + value


def records(data: bytes):
    while len(data) >= 2:
        yield data[0], data[2:2 + data[1]]
        data = data[2 + data[1]:]


def expected_response(version: int, c: bytes, k: bytes) -> bytes:
    if version == 3:
        return bytes([c[0] ^ k[3], c[1], c[2] ^ k[11] ^ k[4], c[3] ^ k[5], k[13] ^ k[6], k[7]])
    h = zlib.crc32(k).to_bytes(4, "little")
    return bytes([c[0] ^ h[0], h[0] ^ c[1] ^ h[3], c[2] ^ h[1] ^ c[1], h[1] ^ c[3], h[3] ^ h[2], h[2] ^ c[3]])


class FakeTracker:
    def __init__(self, version: int, key: bytes | None):
        self.version, self.key = version, key
        self.locked = False
        self.near = True
        self.battery = 180
        self.sound_delay = 0
        self.refuse_sound = False
        self.challenge = secrets.token_bytes(4)
        self.connection = None
        self.pressed = asyncio.Event()

        properties, permissions = Characteristic.Properties, Characteristic.Permissions
        both = permissions.READABLE | permissions.WRITEABLE
        self.status = Characteristic(
            "FFF0", properties.READ | properties.WRITE | properties.NOTIFY, both,
            CharacteristicValue(read=lambda _: bytes([self.version]), write=self.on_status),
        )
        self.auth = Characteristic(
            "FFE0", properties.READ | properties.WRITE, both,
            CharacteristicValue(read=lambda _: self.challenge, write=self.on_auth),
        )
        self.control = Characteristic(
            "FFE1", properties.WRITE | properties.NOTIFY, permissions.WRITEABLE,
            CharacteristicValue(write=self.on_control),
        )

    async def start(self, device: Device) -> None:
        self.device = device
        device.add_service(Service("FE65", [self.status, self.auth, self.control]))
        self.status.on("subscription", self.on_subscribed)
        device.on("connection", self.on_connected)
        await device.power_on()
        await self.advertise()

    async def advertise(self) -> None:
        advert = AdvertisingData([
            (AdvertisingData.FLAGS, bytes([6])),
            (AdvertisingData.COMPLETE_LIST_OF_16_BIT_SERVICE_CLASS_UUIDS, bytes(UUID("FE65"))),
        ])
        name = AdvertisingData([(AdvertisingData.COMPLETE_LOCAL_NAME, self.device.name.encode())])
        await self.device.start_advertising(
            own_address_type=OwnAddressType.RANDOM,
            advertising_data=bytes(advert), scan_response_data=bytes(name),
        )

    def on_connected(self, connection) -> None:
        print("phone connected", flush=True)
        self.connection = connection
        self.challenge = secrets.token_bytes(4)
        connection.on("disconnection", self.on_disconnected)

    def on_disconnected(self, _reason) -> None:
        print("phone disconnected", flush=True)
        self.connection = None
        if self.near:
            asyncio.ensure_future(self.advertise())

    def on_subscribed(self, _connection, notify: bool, _indicate: bool) -> None:
        if notify:
            asyncio.ensure_future(self.notify_status(CONNECTED if self.key else CONNECTED_RESET))

    async def notify_status(self, code: int) -> None:
        await self.device.notify_subscribers(self.status, bytes([code]))

    async def notify_control(self, data: bytes) -> None:
        await self.device.notify_subscribers(self.control, data)

    async def on_status(self, connection, data: bytes) -> None:
        command = data[0]
        print(f"status command {command:#04x}", flush=True)
        if command == UNPAIR and self.version == 3:
            self.key = None
        if command in (UNPAIR, V4_UNPAIR, DROP):
            asyncio.ensure_future(connection.disconnect())

    async def on_auth(self, _connection, data: bytes) -> None:
        for handle, value in records(data):
            if handle == 2:
                if self.key is None:
                    await self.notify_status(WAITING_FOR_KEY)
                elif value == expected_response(self.version, self.challenge, self.key):
                    await self.notify_status(KEY_ACCEPTED)
                else:
                    await self.notify_status(LOCKED if self.locked else KEY_REJECTED)
            elif handle == 3 and self.version == 3 and self.key is None:
                self.key = value
                await self.notify_status(PAIRED)
            elif handle == 4 and self.version == 3:
                asyncio.ensure_future(self.change_owner(value))

    async def change_owner(self, key: bytes) -> None:
        self.pressed.clear()
        await self.notify_status(WAITING_FOR_PRESS)
        print("waiting for a double-press", flush=True)
        try:
            await asyncio.wait_for(self.pressed.wait(), 30)
        except asyncio.TimeoutError:
            return await self.notify_status(PRESS_TIMED_OUT)
        self.key = key
        await self.notify_status(OWNER_CHANGED)

    async def on_control(self, _connection, data: bytes) -> None:
        for handle, value in records(data):
            print(f"control {handle:#04x} = {value.hex()}", flush=True)
            if handle == SOUND:
                await asyncio.sleep(self.sound_delay)
                if self.refuse_sound:
                    raise ATT_Error(ATT_UNLIKELY_ERROR_ERROR)
                await self.notify_status(SOUND_STARTED if value[0] else SOUND_ENDED)
            elif handle == READ:
                await self.notify_control(hlv(FIRMWARE, b"1.4.2") + hlv(HARDWARE, b"D10"))
                await self.notify_control(hlv(BATTERY, bytes([self.battery])))

    async def command(self, line: str) -> str:
        match line.split():
            case ["press"]:
                self.pressed.set()
                await self.notify_control(hlv(SOUND, bytes([1])))
            case ["away"]:
                self.near = False
                if self.connection:
                    await self.connection.disconnect()
                await self.device.stop_advertising()
            case ["near"]:
                if not self.near:
                    self.near = True
                    await self.advertise()
            case ["battery", reading]:
                self.battery = int(reading)
                await self.notify_control(hlv(BATTERY, bytes([self.battery])))
            case ["quiet"]:
                await self.notify_status(SOUND_ENDED)
            case ["slow", seconds]:
                self.sound_delay = float(seconds)
            case ["refuse" | "accept" as answer]:
                self.refuse_sound = answer == "refuse"
            case ["lock"]:
                self.locked = True
            case ["status"]:
                pass
            case _:
                return "unknown command: press, away, near, battery N, quiet, slow N, refuse, accept, lock, status"
        owner = "owned" if self.key else "unowned"
        return f"{'near' if self.near else 'away'}, {'connected' if self.connection else 'not connected'}, {owner}"

    async def serve(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        while line := (await reader.readline()).decode().strip():
            writer.write((await self.command(line) + "\n").encode())
            await writer.drain()
        writer.close()


async def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--v4", action="store_true", help="act as a V4 tracker, whose key is fixed")
    parser.add_argument("--key", type=bytes.fromhex, help="the 16-byte key it already has, as 32 hex digits")
    parser.add_argument("--owned", action="store_true", help="already has a random key from another app")
    parser.add_argument("--name", default="Chipolo", help="the name in the system's picker")
    parser.add_argument("--address", default="F0:F1:F2:F3:F4:F5", help="its random static address")
    parser.add_argument("--port", type=int, default=9870, help="local port for commands")
    parser.add_argument("--transport", default="android-netsim", help="Bumble transport to the emulator")
    options = parser.parse_args()
    if options.key and len(options.key) != 16:
        parser.error("--key needs 32 hex digits")
    key = options.key or (secrets.token_bytes(16) if options.owned or options.v4 else None)

    tracker = FakeTracker(version=4 if options.v4 else 3, key=key)
    async with await open_transport(options.transport) as hci:
        device = Device.with_hci(options.name, Address(options.address), hci.source, hci.sink)
        await tracker.start(device)
        server = await asyncio.start_server(tracker.serve, "localhost", options.port)
        print(f"{options.name} is advertising, commands on port {options.port}", flush=True)
        async with server:
            await hci.source.wait_for_termination()


if __name__ == "__main__":
    asyncio.run(main())
