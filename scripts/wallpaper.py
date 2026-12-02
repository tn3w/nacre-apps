#!/usr/bin/env python3
import argparse
from functools import partial
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw, ImageFilter

WIDTH, HEIGHT = 1224, 2720
RISE = 0.07
INK = 0.25 - RISE
TONES = {"dark": (0, 1), "light": (1, 0)}


def grid():
    y, x = np.mgrid[0:HEIGHT, 0:WIDTH].astype(float)
    return (x - WIDTH / 2) / HEIGHT, (y - HEIGHT / 2) / HEIGHT


def noise(rng, x, y, frequency, octaves=3, stretch=1.0, count=12):
    total = np.zeros_like(x)
    for octave in range(octaves):
        for _ in range(count):
            angle = rng.uniform(0, np.pi)
            wave = 2 * np.pi * frequency * 2**octave * rng.uniform(0.7, 1.3)
            ray = np.cos(angle) * x * stretch + np.sin(angle) * y
            total += np.sin(wave * ray + rng.uniform(0, 2 * np.pi)) / 2**octave
    return total / np.sqrt(count / 2)


def blur(values, radius):
    frequency_y = np.fft.fftfreq(values.shape[0])[:, None]
    frequency_x = np.fft.rfftfreq(values.shape[1])[None]
    kernel = np.exp(-2 * (np.pi * radius) ** 2 * (frequency_x**2 + frequency_y**2))
    return np.fft.irfft2(np.fft.rfft2(values) * kernel, values.shape)


def slopes(height):
    slope_y, slope_x = np.gradient(height, 1 / HEIGHT)
    return slope_x, slope_y


def swirl(rng, x, y, strength, frequency):
    for _ in range(2):
        x, y = (x + strength * noise(rng, x, y, frequency, octaves=2),
                y + strength * noise(rng, x, y, frequency, octaves=2))
    return x, y


def stripes(phase, count):
    return (1 + np.cos(2 * np.pi * count * phase)) / 2


def grating(rng, x, y):
    flow_x, flow_y = swirl(rng, x, y, 0.03, 0.8)
    phase = noise(rng, flow_x, flow_y, 0.3, octaves=2)
    drift = phase + 0.06 * noise(rng, x, y, 0.5, octaves=1)
    lines = stripes(phase, 22) * stripes(drift, 22)
    slope_x, slope_y = slopes(phase)
    glint = stripes((np.arctan2(slope_y, slope_x) - 0.8 + 3 * y) / (2 * np.pi), 1) ** 3
    return blur(lines**1.5 * glint, 0.8) * 0.95


def contour(rng, x, y):
    flow_x, flow_y = swirl(rng, x, y, 0.03, 0.8)
    field = 28 * noise(rng, flow_x, flow_y, 0.35, octaves=2)
    slope_x, slope_y = slopes(field)
    spacing = np.hypot(slope_x, slope_y) / HEIGHT + 1e-6
    lines = np.exp(-((np.abs(field - np.round(field)) / spacing / 1.8) ** 2))
    glint = stripes((np.arctan2(slope_y, slope_x) + 2 * y) / (2 * np.pi), 1) ** 2
    return lines * (0.3 + 0.65 * glint)


def nacre(rng, x, y):
    flow_x, flow_y = swirl(rng, x, y, 0.05, 0.6)
    waviness = noise(rng, flow_x, flow_y, 0.4, octaves=2, stretch=0.4)
    layers = 3 * flow_y + 0.5 * waviness
    shimmer = stripes(0.8 * layers + 0.9 * noise(rng, flow_x, flow_y, 0.5), 1) ** 2
    return blur(stripes(layers, 40) ** 4 * shimmer * 0.9 + 0.12 * shimmer, 0.6)


def phone(scale):
    unit = 2 * scale
    canvas = Image.new("L", (round(73 * unit) + 40, round(153.9 * unit) + 40))
    planes = Image.new("L", canvas.size)
    body = Image.new("L", canvas.size)
    draw = ImageDraw.Draw(canvas)
    flat = ImageDraw.Draw(planes)
    line = round(0.4 * unit)

    def at(*points):
        return [round(value * unit) + 20 for value in points]

    def box(level, left, top, right, bottom, radius, fill=None):
        corners = at(left, top, right, bottom)
        flat.rounded_rectangle(corners, radius * unit, level)
        draw.rounded_rectangle(corners, radius * unit, fill, 255, line)

    def ring(level, center_x, center_y, radius, fill=None):
        left, top = center_x - radius, center_y - radius
        box(level, left, top, center_x + radius, center_y + radius, radius, fill)

    ImageDraw.Draw(body).rounded_rectangle(at(0, 0, 73, 153.9), 10 * unit, 255)
    box(40, 0, 0, 73, 153.9, 10)
    box(70, 1.2, 1.2, 71.8, 152.7, 8.8)
    for top, bottom in [(30, 40), (46, 60)]:
        box(40, -0.8, top, 0, bottom, 0.4)

    box(140, 6, 7, 32, 21, 7, fill=0)
    for center_x in (13, 25):
        ring(60, center_x, 14, 4.5)
        ring(90, center_x, 14, 1.8)
    ring(200, 38, 14, 2.2)

    size = canvas.width // 2, canvas.height // 2
    layers = [np.asarray(layer.resize(size, Image.LANCZOS)) / 255
              for layer in (canvas, planes, body)]
    return [place(layer) for layer in layers]


def place(layer):
    full = np.zeros((HEIGHT, WIDTH))
    top = (HEIGHT - layer.shape[0]) // 2 - round(RISE * HEIGHT)
    left = (WIDTH - layer.shape[1]) // 2
    full[top:top + layer.shape[0], left:left + layer.shape[1]] = layer
    return full


def reflect(rng, x, y, scene):
    rows, columns = np.indices(scene.shape)
    surface = round((INK + 0.5) * HEIGHT)
    depth = np.clip(rows - surface, 0, None)
    ripple = noise(rng, x, y * 6, 1.2, octaves=2, stretch=0.3) * (4 + depth * 0.04)
    source_rows = np.clip(surface - depth + ripple.astype(int), 0, HEIGHT - 1)
    source_columns = np.clip(columns + (ripple * 0.5).astype(int), 0, WIDTH - 1)
    mirror = scene[source_rows, source_columns] * 0.35 * np.exp(-depth / (0.08 * HEIGHT))
    return np.where(rows > surface, mirror, scene)


def emerge(rng, x, y, environment):
    lines, planes, body = phone(WIDTH * 0.66 / 73)
    planes = blur(planes, 3)
    edges = 0.3 * blur(lines, 2.5) + 0.1 * blur(lines, 8)
    height = 0.5 * blur(body, 40) + edges + 0.3 * planes
    slope_x, slope_y = slopes(height)
    shift_x = 0.0009 * slope_x - 0.02 * planes
    shift_y = 0.0009 * slope_y + 0.05 * planes
    light = environment(rng, x - shift_x, y - shift_y)
    curve = np.clip(np.hypot(slope_x, slope_y) / 70, 0, 1)
    glare = np.clip(-slope_y / 90, 0, 1) ** 2
    lift = 0.3 + 0.7 * np.clip((INK - y) / 0.35, 0, 1) ** 1.5
    scene = np.maximum(light * (0.65 + 0.6 * curve), 0.75 * glare) * body * lift
    return reflect(rng, x, y, np.where(y < INK, scene, 0))


BACKGROUNDS = {
    "grating": grating,
    "contour": contour,
    "nacre": nacre,
}
DESIGNS = BACKGROUNDS | {
    f"phone-{name}": partial(emerge, environment=environment)
    for name, environment in BACKGROUNDS.items()
}


def main():
    parser = argparse.ArgumentParser(description="Render nacre sheen wallpapers.")
    parser.add_argument("designs", nargs="*", default=[*DESIGNS])
    parser.add_argument("-s", "--seed", type=int, default=7)
    parser.add_argument("-o", "--out", type=Path, default=Path("wallpapers"))
    parser.add_argument("-t", "--tones", nargs="*", default=[*TONES])
    arguments = parser.parse_args()

    arguments.out.mkdir(parents=True, exist_ok=True)
    x, y = grid()
    for name in arguments.designs:
        rng = np.random.default_rng(arguments.seed)
        values = DESIGNS[name](rng, x, y) + rng.uniform(-0.5, 0.5, x.shape) / 255
        for tone in arguments.tones:
            background, ink = TONES[tone]
            shade = background + (ink - background) * np.clip(values, 0, 1)
            target = arguments.out / f"{name}-{arguments.seed}-{tone}.png"
            Image.fromarray(np.uint8(shade * 255)).save(target)
            print(target)


if __name__ == "__main__":
    main()
