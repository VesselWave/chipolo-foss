#!/usr/bin/env python3
"""Fetch Chipolo V4 tracker pairing keys from a Chipolo account.

One Finder itself declares no INTERNET permission. Run this standalone script on
your computer (or in Termux) to sign in once, print each tracker's 32-character
hex key for pasting into One Finder, and immediately log out.

Uses only the Python 3 standard library.
"""

from __future__ import annotations

import argparse
import getpass
import json
import sys
import urllib.error
import urllib.request
import uuid
from typing import Any

API_BASE = "https://api.chipolo.com/v2/"
APP_VERSION_NAME = "5.14.1"
APP_VERSION_CODE = 5140100
USER_AGENT = f"Chipolo/{APP_VERSION_NAME} OneFinderKeyHelper"


def build_login_payload(email: str, password: str, device_uuid: str | None = None) -> dict[str, Any]:
    return {
        "auth": {
            "email": email,
            "password": password,
        },
        "device": {
            "uuid": device_uuid or str(uuid.uuid4()),
            "os": "and",
            "os_version": "17",
            "model": "OneFinderKeyHelper",
            "lang": "en",
            "push_token": "",
            "battery_level": 100,
            "ui_dark_mode": 0,
            "app_version": APP_VERSION_CODE,
            "data": {"name": "One Finder Key Helper"},
        },
        "lang": "en",
    }


def _api_request(
    method: str,
    path: str,
    *,
    body: dict[str, Any] | None = None,
    token: str | None = None,
    timeout: float = 30.0,
) -> Any:
    headers = {
        "User-Agent": USER_AGENT,
        "Chipolo-Client-State": "active",
        "Chipolo-Client-Version": "0",
        "Accept": "application/json",
    }
    if token:
        headers["Chipolo-Token"] = token
    data = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(body).encode("utf-8")

    request = urllib.request.Request(
        url=API_BASE + path.lstrip("/"),
        data=data,
        headers=headers,
        method=method,
    )
    with urllib.request.urlopen(request, timeout=timeout) as response:
        raw = response.read().decode("utf-8")
        return json.loads(raw) if raw.strip() else None


def parse_trackers(state: dict[str, Any]) -> list[dict[str, Any]]:
    trackers: list[dict[str, Any]] = []
    for item in state.get("chipolos") or []:
        if not isinstance(item, dict) or item.get("deleted") == 1:
            continue
        secret = item.get("secret")
        if not isinstance(secret, str) or not secret.strip():
            continue
        meta = item.get("data") if isinstance(item.get("data"), dict) else {}
        trackers.append(
            {
                "id": item.get("id"),
                "name": meta.get("name") or "(unnamed)",
                "mac": item.get("mac") or "",
                "hardware": item.get("hardware_version") or "",
                "firmware": item.get("fw_version") or "",
                "secret": secret.strip().lower(),
            }
        )
    return trackers


def fetch_trackers(email: str, password: str) -> list[dict[str, Any]]:
    login = _api_request("POST", "auth/login/chipolo", body=build_login_payload(email, password))
    session = (login or {}).get("session") or {}
    token = session.get("token")
    user_id = session.get("user_id")
    if not token or user_id is None:
        raise RuntimeError("Login succeeded without a session token or user_id.")
    try:
        state = _api_request("GET", f"user/{user_id}/state", token=token)
        if not isinstance(state, dict):
            raise RuntimeError("Unexpected response from Chipolo user state endpoint.")
        return parse_trackers(state)
    finally:
        try:
            _api_request("GET", f"user/{user_id}/logout", token=token)
        except Exception as err:
            print(f"Warning: logout failed ({err}); session may still appear in your account.", file=sys.stderr)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Sign in to your Chipolo account once and print each tracker's 32-hex key for One Finder.",
    )
    parser.add_argument("--email", help="Chipolo account email (prompted if omitted)")
    parser.add_argument("--json", action="store_true", help="Output tracker list as JSON")
    args = parser.parse_args(argv)

    email = (args.email or input("Chipolo email: ")).strip()
    if not email:
        print("Error: email is required.", file=sys.stderr)
        return 2
    password = getpass.getpass("Chipolo password: ")
    if not password:
        print("Error: password is required.", file=sys.stderr)
        return 2

    try:
        trackers = fetch_trackers(email, password)
    except urllib.error.HTTPError as err:
        detail = err.read().decode("utf-8", errors="replace").strip()
        print(f"HTTP {err.code}: {detail or err.reason}", file=sys.stderr)
        return 1
    except urllib.error.URLError as err:
        print(f"Network error: {err.reason}", file=sys.stderr)
        return 1
    except Exception as err:
        print(f"Error: {err}", file=sys.stderr)
        return 1

    if args.json:
        print(json.dumps(trackers, indent=2))
        return 0

    if not trackers:
        print("No trackers with pairing keys found on this account.")
        return 0

    for tracker in trackers:
        print(f"Name:     {tracker['name']}")
        if tracker["mac"]:
            print(f"MAC:      {tracker['mac']}")
        if tracker["hardware"] or tracker["firmware"]:
            print(f"Version:  hw {tracker['hardware'] or '-'} / fw {tracker['firmware'] or '-'}")
        print(f"Key:      {tracker['secret']}")
        print()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
