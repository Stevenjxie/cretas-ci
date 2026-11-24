"""Fixed HTTP errors for endpoints that accept chart data."""
import logging

from fastapi import HTTPException
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from fastapi.routing import APIRoute

logger = logging.getLogger(__name__)


def chart_error(status: int, code: str, message: str) -> JSONResponse:
    return JSONResponse(status_code=status, content={
        "success": False, "data": None, "code": code, "message": message,
    })


class ChartInputRoute(APIRoute):
    def get_route_handler(self):
        handle = super().get_route_handler()

        async def route(request):
            try:
                return await handle(request)
            except RequestValidationError:
                return chart_error(422, "INVALID_CHART_INPUT", "Invalid chart input.")
            except HTTPException as error:
                if error.status_code == 422:
                    return chart_error(422, "INVALID_CHART_INPUT", "Invalid chart input.")
                if error.status_code == 500:
                    return chart_error(500, "INTERNAL_ERROR", "Chart analysis failed.")
                raise
            except Exception:
                logger.error("Chart HTTP handler failed")
                return chart_error(500, "INTERNAL_ERROR", "Chart analysis failed.")

        return route
