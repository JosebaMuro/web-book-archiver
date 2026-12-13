"""Dibujo y animación 2D del avatar con Pillow (escritorio).

Igual idea que AvatarView.kt en Android: respiración y balanceo de la cabeza,
parpadeo con el color de la propia piel, cejas, sonrisa y la mandíbula que baja
siguiendo a la voz. Los objetos (y el personaje integrado, un libro) llevan ojos y
boca de dibujo animado.
"""

from __future__ import annotations

import math
import random
from pathlib import Path

from PIL import Image, ImageChops, ImageDraw, ImageFilter

from .avatar import AvatarSpec, Box, left_eye_of, mouth_of, right_eye_of

BG = (24, 26, 32)


class AvatarRenderer:
    def __init__(self, spec: AvatarSpec, folder: Path, size: tuple[int, int]) -> None:
        self.spec = spec
        self.size = size
        self.expression = "NEUTRAL"
        self._expr_since = 0.0
        self._next_blink = 1500.0
        self._blink_start = -1.0
        self._next_glance = 0.0
        self.gaze = (0.0, 0.0)
        self.base: Image.Image | None = None
        self.crop = Box(0, 0, 1, 1)
        self.dst = (0, 0, size[0], size[1])
        img = None
        if spec.image:
            try:
                img = Image.open(folder / spec.image).convert("RGB")
            except OSError:
                img = None
        if img is not None:
            self._prepare(img)

    def set_expression(self, e: str, now: float) -> None:
        if e != self.expression:
            self.expression = e
            self._expr_since = now

    # ------------------------------------------------------------------ preparación
    def _prepare(self, img: Image.Image) -> None:
        W, H = self.size
        face = self.spec.face
        if self.spec.kind == "FACE" and face is not None:
            # Busto alrededor de la cara con la forma de la ventana.
            w, h = face.w * 2.2, face.h * 2.4
            aspect = (W / H) / (img.width / img.height)
            if w / h > aspect:
                h = w / aspect
            else:
                w = h * aspect
            if w > 1:
                h, w = h / w, 1.0
            if h > 1:
                w, h = w / h, 1.0
            cx = min(max(face.cx, w / 2), 1 - w / 2)
            cy = min(max(face.cy + face.h * 0.2, h / 2), 1 - h / 2)
            self.crop = Box(cx - w / 2, cy - h / 2, w, h)
            box = (int(self.crop.x * img.width), int(self.crop.y * img.height),
                   int(self.crop.right * img.width), int(self.crop.bottom * img.height))
            self.base = img.crop(box).resize((W, H), Image.LANCZOS)
            self.dst = (0, 0, W, H)
        else:
            scale = min(W / img.width, H / img.height) * 0.92
            dw, dh = max(1, int(img.width * scale)), max(1, int(img.height * scale))
            canvas = Image.new("RGB", (W, H), BG)
            canvas.paste(img.resize((dw, dh), Image.LANCZOS), ((W - dw) // 2, (H - dh) // 2))
            self.base = canvas
            self.crop = Box(0, 0, 1, 1)
            self.dst = ((W - dw) // 2, (H - dh) // 2, (W + dw) // 2, (H + dh) // 2)
        self.skin = [self._avg(self._above(e)) for e in (self.spec.left_eye, self.spec.right_eye)]
        self.lip = self._avg(self._mouth_patch())

    def _px(self, u: float, v: float) -> tuple[float, float]:
        x0, y0, x1, y1 = self.dst
        return (x0 + (u - self.crop.x) / self.crop.w * (x1 - x0), y0 + (v - self.crop.y) / self.crop.h * (y1 - y0))

    def _rect(self, b: Box) -> tuple[float, float, float, float]:
        x0, y0 = self._px(b.x, b.y)
        x1, y1 = self._px(b.right, b.bottom)
        return (x0, y0, x1, y1)

    def _above(self, e: Box | None) -> Box | None:
        return Box(e.x + e.w * 0.2, e.y - e.h * 0.9, e.w * 0.6, e.h * 0.5) if e else None

    def _mouth_patch(self) -> Box | None:
        m = self.spec.mouth
        return Box(m.x + m.w * 0.3, m.cy - m.h * 0.2, m.w * 0.4, m.h * 0.4) if m else None

    def _avg(self, b: Box | None) -> tuple[int, int, int]:
        if b is None or self.base is None:
            return (200, 160, 140)
        x0, y0, x1, y1 = (int(round(v)) for v in self._rect(b))
        W, H = self.base.size
        x0, x1 = max(0, min(x0, W - 1)), max(1, min(max(x1, x0 + 1), W))
        y0, y1 = max(0, min(y0, H - 1)), max(1, min(max(y1, y0 + 1), H))
        patch = self.base.crop((x0, y0, x1, y1)).resize((1, 1), Image.BOX)
        return patch.getpixel((0, 0))

    # ------------------------------------------------------------------ animación
    def _blink(self, now: float) -> float:
        if self._blink_start < 0 and now >= self._next_blink:
            self._blink_start = now
            self._next_blink = now + (350 if random.random() < 0.15 else 2500 + random.random() * 3500)
        if self._blink_start < 0:
            return 0.0
        e = now - self._blink_start
        if e < 70:
            return e / 70
        if e < 170:
            return 1 - (e - 70) / 100
        self._blink_start = -1
        return 0.0

    def _update_gaze(self, now: float) -> None:
        if now < self._next_glance:
            return
        self._next_glance = now + 1200 + random.random() * 2500
        if self.expression == "THINKING":
            self.gaze = (0.35, -0.45)
        else:
            self.gaze = (0.0 if random.random() < 0.6 else random.uniform(-0.3, 0.3),
                         0.0 if random.random() < 0.7 else random.uniform(-0.15, 0.15))

    def _smile(self) -> float:
        return {"HAPPY": 1.0, "SURPRISED": 0.2, "SORRY": -0.7, "CURIOUS": 0.3}.get(self.expression, 0.15)

    def _brows(self) -> float:
        return {"SURPRISED": 1.0, "CURIOUS": 0.6, "HAPPY": 0.35, "SORRY": 0.45}.get(self.expression, 0.0)

    def frame(self, now: float, mouth: tuple[float, float]) -> Image.Image:
        """Imagen del avatar en el instante ``now`` (ms) con la boca ``mouth`` (apertura, anchura)."""
        W, H = self.size
        t = now / 1000
        o = min(max(mouth[0], 0.0), 1.0)
        blink = self._blink(now)
        self._update_gaze(now)
        if self.base is not None and self.spec.kind == "FACE" and self.spec.face is not None:
            img = self._face(o, mouth[1], blink)
        else:
            img = self._cartoon(o, mouth[1], blink)
        tilt = 1.2 * math.sin(t * 2 * math.pi / 7) + (1.5 * math.sin(t * 5.3) * o if o > 0.05 else 0)
        tilt += {"CURIOUS": 5.0, "THINKING": -4 + 1.5 * math.sin(t * 1.3), "SORRY": -3.0}.get(self.expression, 0.0)
        breath = 1 + 0.008 * math.sin(t * 2 * math.pi / 4)
        if self.expression == "SURPRISED":
            breath *= 1 + 0.04 * math.exp(-(now - self._expr_since) / 400)
        if abs(breath - 1) > 0.001:
            sw, sh = int(W * breath), int(H * breath)
            big = img.resize((sw, sh), Image.BILINEAR)
            img = big.crop(((sw - W) // 2, sh - H - int(H * 0.05 * (breath - 1)), (sw - W) // 2 + W, sh - int(H * 0.05 * (breath - 1))))
        img = img.rotate(tilt, resample=Image.BICUBIC, center=(W / 2, H * 0.95), fillcolor=BG)
        if self.expression == "THINKING":
            d = ImageDraw.Draw(img)
            r = min(W, H) * 0.025
            for i in range(3):
                a = 0.35 + 0.65 * (math.sin(t * 4 - i * 0.9) + 1) / 2
                c = tuple(int(BG[k] + (v - BG[k]) * a) for k, v in enumerate((200, 200, 220)))
                x, y = W * 0.78 + i * r * 3, H * 0.12
                d.ellipse((x - r, y - r, x + r, y + r), fill=c)
        return img

    def _face(self, o: float, wide: float, blink: float) -> Image.Image:
        assert self.base is not None
        img = self.base.copy()
        sp = self.spec
        f, mo = sp.face, sp.mouth or mouth_of(sp.face)
        le, re_ = sp.left_eye or left_eye_of(f), sp.right_eye or right_eye_of(f)
        fx0, fy0, fx1, fy1 = self._rect(f)
        mx0, my0, mx1, my1 = self._rect(mo)
        mcx, mcy, mh, mw = (mx0 + mx1) / 2, (my0 + my1) / 2, my1 - my0, mx1 - mx0
        fw = fx1 - fx0
        # Mandíbula: la parte de la cara bajo la boca baja; el hueco es el interior de la boca.
        drop = int(round(o * mh * 1.25))
        if drop > 0:
            x0, x1 = int(mcx - fw * 0.42), int(mcx + fw * 0.42)
            y0, y1 = int(mcy), int(min(img.height, fy1 + (fy1 - fy0) * 0.12))
            if x1 > x0 and y1 > y0:
                jaw = self.base.crop((x0, y0, x1, y1))
                mask = Image.new("L", jaw.size, 0)
                ImageDraw.Draw(mask).ellipse((0, -jaw.height, jaw.width, jaw.height * 1.6), fill=255)
                # El borde inferior (cuello) se funde para no notar el corte.
                grad = Image.linear_gradient("L").resize(jaw.size).transpose(Image.FLIP_TOP_BOTTOM)
                mask = ImageChops.multiply(mask, grad.point(lambda v: min(255, v * 3)))
                mask = mask.filter(ImageFilter.GaussianBlur(max(1, jaw.width // 30)))
                # Interior de la boca, con bordes suaves que se funden con los labios.
                hw = mw * (0.6 + 0.4 * min(max(wide, 0), 1)) * (0.8 + 0.2 * o) / 2
                layer = Image.new("RGBA", img.size, (0, 0, 0, 0))
                ld = ImageDraw.Draw(layer)
                ld.ellipse((mcx - hw, mcy - drop * 0.25, mcx + hw, mcy + drop * 1.05), fill=self.lip + (255,))
                ld.ellipse((mcx - hw * 0.85, mcy - drop * 0.15, mcx + hw * 0.85, mcy + drop * 0.95), fill=(45, 14, 16, 255))
                if o > 0.4:
                    ld.rectangle((mcx - hw * 0.55, mcy - drop * 0.1, mcx + hw * 0.55, mcy + drop * 0.15), fill=(230, 225, 215, int(120 + 100 * o)))
                layer = layer.filter(ImageFilter.GaussianBlur(max(1, mh / 10)))
                img.paste(layer, (0, 0), layer)
                img.paste(jaw, (x0, y0 + drop), mask)
        # Párpados con el color de la piel de encima del ojo.
        amount = max(blink, 0.12 if self.expression == "HAPPY" else 0.0)
        if amount > 0.02:
            d = ImageDraw.Draw(img)
            for eye, skin in ((le, self.skin[0]), (re_, self.skin[1])):
                x0, y0, x1, y1 = self._rect(eye)
                edge = y0 + (y1 - y0) * amount * 1.1
                lid = Image.new("L", img.size, 0)
                ld = ImageDraw.Draw(lid)
                ld.ellipse((x0, y0 - (y1 - y0) * 0.15, x1, y1 + (y1 - y0) * 0.1), fill=255)
                ld.rectangle((0, edge, img.width, img.height), fill=0)
                img.paste(skin, (0, 0), lid)
                d.line((x0 + (x1 - x0) * 0.1, edge, x1 - (x1 - x0) * 0.1, edge),
                       fill=tuple(c // 3 for c in skin), width=max(1, int((y1 - y0) * 0.12)))
        # Cejas: se levanta la franja de encima de cada ojo.
        b = self._brows()
        if b > 0:
            for eye in (le, re_):
                x0, y0, x1, y1 = self._rect(eye)
                eh = y1 - y0
                lift = int(round(b * eh * 0.5))
                if lift <= 0:
                    continue
                bx0, by0, bx1, by1 = int(x0 - eh * 0.3), int(y0 - eh * 2.2), int(x1 + eh * 0.3), int(y0 - eh * 0.3)
                if by0 < 0 or bx1 <= bx0 or by1 <= by0:
                    continue
                band = self.base.crop((bx0, by0, bx1, by1))
                mask = Image.new("L", band.size, 0)
                ImageDraw.Draw(mask).ellipse((0, 0, band.width, band.height), fill=255)
                mask = mask.filter(ImageFilter.GaussianBlur(max(1, band.height // 4)))
                img.paste(band, (bx0, by0 - lift), mask)
        return img

    def _cartoon(self, o: float, wide: float, blink: float) -> Image.Image:
        W, H = self.size
        if self.base is not None:
            img = self.base.copy()
            ax0, ay0, ax1, ay1 = self.dst
            f = self.spec.face or Box(0.2, 0.22, 0.6, 0.56)
            le = self.spec.left_eye or left_eye_of(f)
            re_ = self.spec.right_eye or right_eye_of(f)
            mo = self.spec.mouth or mouth_of(f)
        else:
            img = Image.new("RGB", (W, H), BG)
            ax0, ay0, ax1, ay1 = self._book(img)
            f = Box(0.2, 0.22, 0.6, 0.56)
            le, re_, mo = left_eye_of(f), right_eye_of(f), mouth_of(f)
        # Estirar y encoger al hablar, con el pie fijo.
        if o > 0.02:
            sy, sx = 1 + 0.05 * o, 1 - 0.025 * o
            sw, sh = int(W * sx), int(H * sy)
            st = img.resize((sw, sh), Image.BILINEAR)
            canvas = Image.new("RGB", (W, H), BG)
            canvas.paste(st, ((W - sw) // 2, H - sh))
            img = canvas
            cx, base_y = W / 2, H

            def tr(x: float, y: float) -> tuple[float, float]:
                return (cx + (x - cx) * sx, base_y + (y - base_y) * sy)
        else:
            def tr(x: float, y: float) -> tuple[float, float]:
                return (x, y)

        def at(u: float, v: float) -> tuple[float, float]:
            return tr(ax0 + u * (ax1 - ax0), ay0 + v * (ay1 - ay0))

        d = ImageDraw.Draw(img)
        er = max(abs(at(le.right, 0)[0] - at(le.x, 0)[0]), abs(at(re_.right, 0)[0] - at(re_.x, 0)[0])) * 0.62
        lw = max(2, int(er * 0.15))
        for i, e in enumerate((le, re_)):
            cx, cy = at(e.cx, e.cy)
            op = max(1 - blink, 0.08) * (0.75 if self.expression == "HAPPY" else 1)
            d.ellipse((cx - er, cy - er * 1.15 * op, cx + er, cy + er * 1.15 * op), fill="white", outline=(40, 40, 50), width=lw)
            if op > 0.3:
                pr = er * 0.45 * min(op, 1)
                px, py = cx + self.gaze[0] * er * 0.5, cy + self.gaze[1] * er * 0.5 * op
                d.ellipse((px - pr, py - pr, px + pr, py + pr), fill=(30, 30, 40))
                d.ellipse((px - pr * 0.6, py - pr * 0.7, px - pr * 0.05, py - pr * 0.15), fill="white")
            up = self._brows() * er * 0.6
            sad = er * 0.35 if self.expression == "SORRY" else 0
            inner = cx + er * 0.8 if i == 0 else cx - er * 0.8
            outer = cx - er * 0.8 if i == 0 else cx + er * 0.8
            d.line((outer, cy - er * 1.55 - up + sad, inner, cy - er * 1.55 - up - sad), fill=(40, 40, 50), width=max(3, int(er * 0.2)))
        mcx, mcy = at(mo.cx, mo.cy)
        hw = (at(mo.right, 0)[0] - at(mo.x, 0)[0]) / 2 * max(0.5, 0.7 + 0.5 * min(max(wide, 0), 1))
        s = self._smile()
        if o < 0.06:
            pts = [(mcx - hw + 2 * hw * k / 12, mcy - s * hw * 0.25 + s * hw * 0.7 * math.sin(math.pi * k / 12)) for k in range(13)]
            d.line(pts, fill=(40, 30, 35), width=max(3, int(er * 0.18)), joint="curve")
        else:
            h = o * hw * 1.1
            top = [(mcx - hw + 2 * hw * k / 12, mcy - s * hw * 0.2 - h * 0.12 * math.sin(math.pi * k / 12)) for k in range(13)]
            bottom = [(mcx + hw - 2 * hw * k / 12, mcy - s * hw * 0.2 + h * 0.8 * math.sin(math.pi * k / 12)) for k in range(13)]
            d.polygon(top + bottom, fill=(90, 25, 35), outline=(40, 30, 35))
            if o > 0.35:
                d.ellipse((mcx - hw * 0.45, mcy + h * 0.2, mcx + hw * 0.45, mcy + h * 0.6), fill=(220, 100, 110))
        return img

    def _book(self, img: Image.Image) -> tuple[float, float, float, float]:
        W, H = img.size
        side = min(W, H) * 0.86
        left, top = (W - side) / 2, (H - side) / 2 + side * 0.04
        r = (left + side * 0.08, top, left + side * 0.92, top + side * 0.92)
        rad = int(side * 0.07)
        d = ImageDraw.Draw(img)
        o3, o1 = side * 0.03, side * 0.015
        d.rounded_rectangle((r[0] + o3, r[1] + o3, r[2] + o3, r[3] + o3), rad, fill=(36, 72, 140))
        d.rounded_rectangle((r[0] + o1, r[1] + o1, r[2] + o1, r[3] + o1), rad, fill=(250, 246, 235))
        d.rounded_rectangle(r, rad, fill=(63, 111, 181))
        d.rounded_rectangle((r[0], r[1], r[0] + side * 0.1, r[3]), rad, fill=(48, 90, 160))
        return r
