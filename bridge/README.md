# Muse Calling Agent — FastAPI Bridge

Python FastAPI bridge that sends high-priority data-only Firebase Cloud Messaging (FCM) wake-ups to **Muse Calling Agent** on Android and exposes an outbound-call API for Meta Muse.

## Endpoints
- `GET /health` — public health check
- `POST /call` — initiate an incoming call (`{"message": "...", "to": "optional", "caller_name": "Muse"}`) → returns `{"call_id": "...", "status": "placed"}`
- `GET /call/{call_id}` — check call outcome (`{"status": "ringing|answered|missed|failed", "duration_sec": 0}`)
- `POST /api/devices/register` — Android app registers its FCM token
- `POST /api/calls/{call_id}/status` — Android app reports `answered`, `declined`, `missed_timeout`, `ended`

When `MUSE_BRIDGE_API_KEY` is set, send it via `X-API-Key: <key>` or `Authorization: Bearer <key>`.

## Local run
```powershell
cd c:\Users\Pinak\AndroidStudioProjects\musecallingagent\bridge
.\.venv\Scripts\uvicorn.exe app:app --host 0.0.0.0 --port 8000
```

## Deploy to Render (₹0 Free Tier)
1. Push this repo to GitHub (`firebase-service-account.json` and `google-services.json` are gitignored).
2. On [Render](https://render.com) → **New → Blueprint** (or **New → Web Service** with Root Directory `bridge`).
3. Set these Environment Variables in Render:
   - `MUSE_BRIDGE_API_KEY`: a strong random secret key
   - `FIREBASE_SERVICE_ACCOUNT_JSON`: paste the full contents of `bridge/firebase-service-account.json`
   - `MUSE_FALLBACK_FCM_TOKEN`: paste your phone's FCM token (so restarts never lose your phone)
4. Optional keep-alive (₹0): set [cron-job.org](https://www.cron-job.org) to `GET https://<your-app>.onrender.com/health` every 10 minutes.
