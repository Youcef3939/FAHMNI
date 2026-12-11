import json
import logging
import time
from contextlib import asynccontextmanager
from typing import AsyncIterator


logger = logging.getLogger("fahimni.metrics")


@asynccontextmanager
async def measure_step(request_id: str, step: str) -> AsyncIterator[None]:
    started = time.perf_counter()
    status = "ok"
    try:
        yield
    except Exception as exc:
        status = "error"
        logger.warning(
            json.dumps(
                {
                    "request_id": request_id,
                    "step": step,
                    "status": status,
                    "error_type": type(exc).__name__,
                    "latency_ms": round((time.perf_counter() - started) * 1000, 2),
                }
            )
        )
        raise
    else:
        logger.info(
            json.dumps(
                {
                    "request_id": request_id,
                    "step": step,
                    "status": status,
                    "latency_ms": round((time.perf_counter() - started) * 1000, 2),
                }
            )
        )
