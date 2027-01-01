"""Phone Agent gateway: app skeleton, Bearer auth and /health.

Auth is set on the app itself, so every route added with @app.get/@app.post
(or app.include_router) is protected without extra code.
"""

import os
import secrets
from pathlib import Path

from dotenv import load_dotenv
from fastapi import Depends, FastAPI, HTTPException, status
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer

# For manual runs. Under systemd the variables are already set and win.
load_dotenv(Path(__file__).with_name(".env"))

MIN_SECRET_LENGTH = 32
AGENT_SHARED_SECRET = os.getenv("AGENT_SHARED_SECRET", "").strip()

# Fail closed: never start with a missing or weak secret.
if len(AGENT_SHARED_SECRET) < MIN_SECRET_LENGTH:
    raise RuntimeError(
        f"AGENT_SHARED_SECRET must be at least {MIN_SECRET_LENGTH} characters. "
        "Set it in server/.env"
    )

bearer = HTTPBearer(auto_error=False)


def require_auth(
    credentials: HTTPAuthorizationCredentials | None = Depends(bearer),
) -> None:
    # Compare bytes: compare_digest raises TypeError on non-ASCII strings.
    if credentials is None or not secrets.compare_digest(
        credentials.credentials.encode(), AGENT_SHARED_SECRET.encode()
    ):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Unauthorized",
            headers={"WWW-Authenticate": "Bearer"},
        )


# The built-in docs pages skip app dependencies, so they are turned off.
app = FastAPI(
    title="Phone Agent Gateway",
    dependencies=[Depends(require_auth)],
    docs_url=None,
    redoc_url=None,
    openapi_url=None,
)


@app.get("/health")
def health() -> dict[str, str]:
    return {"status": "ok"}
