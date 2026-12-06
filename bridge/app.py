"""Muse Calling Agent — FastAPI + FCM Bridge.

Receives outbound call requests from Meta Muse (or test clients) and delivers
high-priority data-only FCM messages to the Android app. Holds no AI agent
or independent task scheduler.
"""

from __future__ import annotations

import json
import os
import sqlite3
import uuid
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

import firebase_admin
from fastapi import Depends, FastAPI, Header, HTTPException, status
from firebase_admin import credentials, messaging
from pydantic import BaseModel, Field

BASE_DIR = Path(__file__).resolve().parent
DB_PATH = Path(os.getenv("MUSE_BRIDGE_DB_PATH", str(BASE_DIR / "bridge_state.db")))
SERVICE_ACCOUNT_PATH = Path(
    os.getenv(
        "FIREBASE_SERVICE_ACCOUNT_PATH",
        str(BASE_DIR / "firebase-service-account.json"),
    )
)
SERVICE_ACCOUNT_JSON = os.getenv("FIREBASE_SERVICE_ACCOUNT_JSON", "").strip()
FALLBACK_FCM_TOKEN = os.getenv("MUSE_FALLBACK_FCM_TOKEN", "").strip()
BRIDGE_API_KEY = os.getenv("MUSE_BRIDGE_API_KEY", "").strip()

VALID_CALL_STATUSES = {
    "ringing",
    "answered",
    "declined",
    "missed_timeout",
    "ended",
    "failed",
}

_db_initialized = False


def utc_now() -> datetime:
    return datetime.now(timezone.utc)


def utc_now_iso() -> str:
    return utc_now().isoformat()


def _connect_db() -> sqlite3.Connection:
    conn = sqlite3.connect(DB_PATH)
    conn.row_factory = sqlite3.Row
    return conn


def init_db() -> None:
    global _db_initialized
    with _connect_db() as conn:
        conn.execute(
            """
            CREATE TABLE IF NOT EXISTS devices (
                device_id TEXT PRIMARY KEY,
                fcm_token TEXT NOT NULL,
                device_name TEXT NOT NULL,
                app_version TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """
        )
        conn.execute(
            """
            CREATE TABLE IF NOT EXISTS calls (
                call_id TEXT PRIMARY KEY,
                device_id TEXT NOT NULL,
                caller_name TEXT NOT NULL,
                message TEXT NOT NULL,
                status TEXT NOT NULL,
                fcm_message_id TEXT,
                user_reply TEXT,
                answered_at TEXT,
                ended_at TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """
        )
        # Lightweight forward migration for existing local DBs.
        existing_cols = {
            row["name"]
            for row in conn.execute("PRAGMA table_info(calls)").fetchall()
        }
        for col_name in ("user_reply", "answered_at", "ended_at"):
            if col_name not in existing_cols:
                conn.execute(f"ALTER TABLE calls ADD COLUMN {col_name} TEXT")
        conn.commit()
    _db_initialized = True


def get_db() -> sqlite3.Connection:
    if not _db_initialized:
        init_db()
    return _connect_db()


def ensure_firebase_initialized() -> bool:
    if firebase_admin._apps:
        return True
    if SERVICE_ACCOUNT_JSON:
        info = json.loads(SERVICE_ACCOUNT_JSON)
        cred = credentials.Certificate(info)
        firebase_admin.initialize_app(cred)
        return True
    if SERVICE_ACCOUNT_PATH.exists():
        cred = credentials.Certificate(str(SERVICE_ACCOUNT_PATH))
        firebase_admin.initialize_app(cred)
        return True
    return False


@asynccontextmanager
async def lifespan(_: FastAPI):
    init_db()
    ensure_firebase_initialized()
    yield


app = FastAPI(
    title="Muse Calling Agent Bridge",
    description="Outbound incoming-call trigger and call status bridge for Meta Muse.",
    version="0.3.0",
    lifespan=lifespan,
)


def require_api_key(
    x_api_key: str | None = Header(default=None),
    authorization: str | None = Header(default=None),
) -> None:
    if not BRIDGE_API_KEY:
        return
    token = x_api_key.strip() if x_api_key else None
    if not token and authorization and authorization.lower().startswith("bearer "):
        token = authorization[7:].strip()
    if token != BRIDGE_API_KEY:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Invalid or missing bridge API key.",
        )


class DeviceRegisterRequest(BaseModel):
    device_id: str = Field(min_length=1, max_length=128)
    fcm_token: str = Field(min_length=10, max_length=4096)
    device_name: str = Field(default="Android Device", max_length=128)
    app_version: str = Field(default="0.3.0", max_length=64)


class InitiateCallRequest(BaseModel):
    message: str = Field(min_length=1, max_length=1000)
    to: str | None = Field(default=None, max_length=128)
    caller_name: str = Field(default="Muse", min_length=1, max_length=64)
    call_id: str | None = Field(default=None, max_length=128)
    device_id: str | None = Field(default=None, max_length=128)


class CallStatusUpdateRequest(BaseModel):
    status: str = Field(min_length=1, max_length=32)
    user_reply: str | None = Field(default=None, max_length=2000)


def _resolve_target_device(requested_device_id: str | None) -> tuple[str, str]:
    with get_db() as conn:
        if requested_device_id:
            row = conn.execute(
                "SELECT device_id, fcm_token FROM devices WHERE device_id = ?",
                (requested_device_id.strip(),),
            ).fetchone()
        else:
            row = conn.execute(
                "SELECT device_id, fcm_token FROM devices ORDER BY updated_at DESC LIMIT 1"
            ).fetchone()

    if row is not None:
        return row["device_id"], row["fcm_token"]
    if FALLBACK_FCM_TOKEN:
        return "fallback-device", FALLBACK_FCM_TOKEN
    raise HTTPException(
        status_code=status.HTTP_404_NOT_FOUND,
        detail="No registered Android device found. Open Muse Calling Agent on your phone to register its FCM token.",
    )


def _place_call(payload: InitiateCallRequest) -> dict[str, Any]:
    if not ensure_firebase_initialized():
        raise HTTPException(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            detail="Firebase credentials are not configured.",
        )

    device_id, fcm_token = _resolve_target_device(payload.device_id)
    call_id = (payload.call_id or str(uuid.uuid4())).strip()
    caller_name = payload.caller_name.strip() or "Muse"
    message_text = payload.message.strip()
    now = utc_now_iso()

    # Data-only high-priority FCM message: invokes FirebaseMessagingService.onMessageReceived()
    # on Android without generic OS notification fallback.
    fcm_message = messaging.Message(
        token=fcm_token,
        data={
            "type": "incoming_call",
            "call_id": call_id,
            "caller_name": caller_name,
            "message": message_text,
            "timestamp": now,
        },
        android=messaging.AndroidConfig(
            priority="high",
            ttl=30,
        ),
    )

    try:
        fcm_message_id = messaging.send(fcm_message)
    except Exception as exc:
        with get_db() as conn:
            conn.execute(
                """
                INSERT INTO calls (call_id, device_id, caller_name, message, status, fcm_message_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (call_id, device_id, caller_name, message_text, "failed", None, now, now),
            )
            conn.commit()
        raise HTTPException(
            status_code=status.HTTP_502_BAD_GATEWAY,
            detail=f"FCM send failed: {exc}",
        ) from exc

    with get_db() as conn:
        conn.execute(
            """
            INSERT INTO calls (call_id, device_id, caller_name, message, status, fcm_message_id, created_at, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (call_id, device_id, caller_name, message_text, "ringing", fcm_message_id, now, now),
        )
        conn.commit()

    return {
        "ok": True,
        "call_id": call_id,
        "device_id": device_id,
        "status": "placed",
        "call_state": "ringing",
        "fcm_message_id": fcm_message_id,
    }


def _compute_duration_sec(row: sqlite3.Row) -> int:
    answered_raw = row["answered_at"]
    if not answered_raw:
        return 0
    answered_dt = datetime.fromisoformat(answered_raw)
    end_raw = row["ended_at"]
    end_dt = datetime.fromisoformat(end_raw) if end_raw else utc_now()
    return max(0, int(round((end_dt - answered_dt).total_seconds())))


def _format_muse_call_status(row: sqlite3.Row) -> dict[str, Any]:
    raw_status = row["status"]
    if raw_status in ("answered", "ended"):
        muse_status = "answered"
    elif raw_status in ("declined", "missed_timeout"):
        muse_status = "missed"
    elif raw_status == "failed":
        muse_status = "failed"
    else:
        muse_status = "ringing"

    return {
        "call_id": row["call_id"],
        "status": muse_status,
        "call_state": raw_status,
        "duration_sec": _compute_duration_sec(row),
        "message": row["message"],
        "user_reply": row["user_reply"],
        "created_at": row["created_at"],
        "updated_at": row["updated_at"],
    }


@app.get("/health")
def health() -> dict[str, Any]:
    firebase_ready = ensure_firebase_initialized()
    with get_db() as conn:
        device_count = conn.execute("SELECT COUNT(*) FROM devices").fetchone()[0]
    return {
        "status": "ok",
        "firebase_initialized": firebase_ready,
        "registered_devices": device_count,
        "has_fallback_token": bool(FALLBACK_FCM_TOKEN),
        "auth_enabled": bool(BRIDGE_API_KEY),
    }


@app.post("/api/devices/register")
def register_device(
    payload: DeviceRegisterRequest,
    _: None = Depends(require_api_key),
) -> dict[str, Any]:
    now = utc_now_iso()
    with get_db() as conn:
        conn.execute(
            """
            INSERT INTO devices (device_id, fcm_token, device_name, app_version, updated_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(device_id) DO UPDATE SET
                fcm_token = excluded.fcm_token,
                device_name = excluded.device_name,
                app_version = excluded.app_version,
                updated_at = excluded.updated_at
            """,
            (
                payload.device_id.strip(),
                payload.fcm_token.strip(),
                payload.device_name.strip(),
                payload.app_version.strip(),
                now,
            ),
        )
        conn.commit()
    return {
        "ok": True,
        "device_id": payload.device_id.strip(),
        "updated_at": now,
    }


@app.get("/api/devices")
def list_devices(_: None = Depends(require_api_key)) -> dict[str, Any]:
    with get_db() as conn:
        rows = conn.execute(
            "SELECT device_id, device_name, app_version, updated_at FROM devices ORDER BY updated_at DESC"
        ).fetchall()
    return {"devices": [dict(row) for row in rows]}


@app.post("/call")
def place_call_muse(
    payload: InitiateCallRequest,
    _: None = Depends(require_api_key),
) -> dict[str, Any]:
    return _place_call(payload)


@app.get("/call/{call_id}")
def get_call_muse(
    call_id: str,
    _: None = Depends(require_api_key),
) -> dict[str, Any]:
    with get_db() as conn:
        row = conn.execute("SELECT * FROM calls WHERE call_id = ?", (call_id,)).fetchone()
    if row is None:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail=f"Call '{call_id}' not found.",
        )
    return _format_muse_call_status(row)


@app.post("/api/calls/initiate")
def initiate_call(
    payload: InitiateCallRequest,
    _: None = Depends(require_api_key),
) -> dict[str, Any]:
    return _place_call(payload)


@app.post("/api/calls/{call_id}/status")
def update_call_status(
    call_id: str,
    payload: CallStatusUpdateRequest,
    _: None = Depends(require_api_key),
) -> dict[str, Any]:
    new_status = payload.status.strip().lower()
    if new_status not in VALID_CALL_STATUSES:
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST,
            detail=f"Unsupported status '{new_status}'.",
        )
    now = utc_now_iso()
    with get_db() as conn:
        existing = conn.execute(
            "SELECT answered_at, ended_at, user_reply FROM calls WHERE call_id = ?",
            (call_id,),
        ).fetchone()
        if existing is None:
            raise HTTPException(
                status_code=status.HTTP_404_NOT_FOUND,
                detail=f"Call '{call_id}' not found.",
            )

        answered_at = existing["answered_at"]
        ended_at = existing["ended_at"]
        if new_status == "answered" and not answered_at:
            answered_at = now
        if new_status == "ended":
            if not answered_at:
                answered_at = now
            ended_at = now

        user_reply = payload.user_reply.strip() if payload.user_reply else existing["user_reply"]
        conn.execute(
            """
            UPDATE calls
            SET status = ?, user_reply = ?, answered_at = ?, ended_at = ?, updated_at = ?
            WHERE call_id = ?
            """,
            (new_status, user_reply, answered_at, ended_at, now, call_id),
        )
        conn.commit()
    return {"ok": True, "call_id": call_id, "status": new_status, "updated_at": now}


@app.get("/api/calls/{call_id}")
def get_call_status(
    call_id: str,
    _: None = Depends(require_api_key),
) -> dict[str, Any]:
    with get_db() as conn:
        row = conn.execute("SELECT * FROM calls WHERE call_id = ?", (call_id,)).fetchone()
    if row is None:
        raise HTTPException(
            status_code=status.HTTP_404_NOT_FOUND,
            detail=f"Call '{call_id}' not found.",
        )
    return _format_muse_call_status(row)


@app.get("/api/calls")
def list_calls(_: None = Depends(require_api_key)) -> dict[str, Any]:
    with get_db() as conn:
        rows = conn.execute(
            "SELECT * FROM calls ORDER BY created_at DESC LIMIT 20"
        ).fetchall()
    return {"calls": [_format_muse_call_status(row) for row in rows]}
