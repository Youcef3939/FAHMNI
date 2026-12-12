from io import BytesIO

from PIL import Image, ImageOps, UnidentifiedImageError


MAX_PIXELS = 50_000_000
MAX_SIDE = 2400
JPEG_QUALITY = 90


class ImageDecodeError(ValueError):
    """The upload is not a decodable image."""


def sanitize_image(data: bytes) -> bytes:
    """Decode and re-encode as a fresh JPEG so EXIF/GPS and other metadata are dropped.

    The result is built from pixels only (no EXIF, ICC or XMP is passed to the
    encoder). Orientation is applied first so rotated phone photos stay upright.
    """
    try:
        with Image.open(BytesIO(data)) as image:
            if image.width * image.height > MAX_PIXELS:
                raise ImageDecodeError("The image is too large to process.")
            image.load()
            upright = ImageOps.exif_transpose(image)
            rgb = upright.convert("RGB")
            rgb.thumbnail((MAX_SIDE, MAX_SIDE))
            output = BytesIO()
            rgb.save(output, format="JPEG", quality=JPEG_QUALITY)
            return output.getvalue()
    except ImageDecodeError:
        raise
    except (
        UnidentifiedImageError,
        Image.DecompressionBombError,
        OSError,
        ValueError,
        SyntaxError,
        EOFError,
    ) as exc:
        raise ImageDecodeError("The image could not be decoded.") from exc
