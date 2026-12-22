#!/usr/bin/env python3
"""Sculpts Ripcord's phone character and renders its picture. Run it from the project's root.

It's one smooth distance field, lit with the same formula as UnwrapShaders.PEARL, so it matches Couchdive's cushion.
That one is drawn live by the app; ArtworkTest takes its picture. Needs numpy and Pillow.
"""
import numpy as np
from PIL import Image

F = np.float32
def vec(*v): return np.array(v, F)
def unit(v): return v / np.maximum(np.linalg.norm(v, axis=-1, keepdims=True), 1e-9)

def box(p, centre, half, r):
    """A box whose edges are rounded by r."""
    q = np.abs(p - vec(*centre)) - (vec(*half) - r)
    return np.linalg.norm(np.maximum(q, 0), axis=-1) + np.minimum(q.max(-1), 0) - r

def join(a, b, k):
    """Union with a soft crease of width k."""
    h = np.maximum(k - np.abs(a - b), 0) / k
    return np.minimum(a, b) - h*h*h*k/6

def turn(pitch, yaw, roll=0):
    cp, sp, cy, sy, cr, sr = (f(a) for a in (pitch, yaw, roll) for f in (np.cos, np.sin))
    x = np.array([[1,0,0],[0,cp,-sp],[0,sp,cp]]); y = np.array([[cy,0,sy],[0,1,0],[-sy,0,cy]])
    z = np.array([[cr,-sr,0],[sr,cr,0],[0,0,1]])
    return (z @ x @ y).astype(F)

class Phone:
    EYES = [(-.18, .22), (.18, .22)]
    EYE = (.098, .155, .07)
    EYE_Z = .235
    TILT = turn(.05, -.36, -.09)
    def __call__(self, p):
        x, y, z = p[..., 0], p[..., 1], p[..., 2]
        # Pillowy, so the light rolls across its face.
        full = np.maximum(0, 1 - (x/.60)**2) * np.maximum(0, 1 - (y/1.02)**2)
        body = box(p, (0, 0, 0), (.57, .96, .18), .175) - .12 * full * np.clip(z / .15, 0, 1)
        # A shallow screen, set into the front.
        flat = np.stack([x, y, np.zeros_like(x)], -1)
        edge = box(flat, (0, 0, 0), (.455, .845, 1), .15)
        dent = .034 / (1 + np.exp(np.clip(edge / .011, -40, 40)))
        body = body + dent * (z > 0)
        for cy, h in ((.42, .10), (.13, .10)):
            body = join(body, box(p, (-.575, cy, 0), (.035, h, .055), .034), .02)
        return join(body, box(p, (.575, .30, 0), (.035, .17, .055), .034), .02)

def slope(f, p, e=.002):
    k = np.array([[1,-1,-1],[-1,-1,1],[-1,1,-1],[1,1,1]], F)
    p = p.astype(np.float64) # Single precision leaves a faint grid on flat parts.
    return unit(sum(d * f(p + d*e)[..., None] for d in k)).astype(F)

GOLD = np.pi * (3 - 5**.5)
def shade_in_creases(f, p, n, rays=24):
    """How much of the sky nearby parts hide, from 0 (open) to 1."""
    out = np.zeros(len(p), F)
    up = np.where(np.abs(n[:, :1]) < .7, vec(1,0,0), vec(0,1,0))
    a = unit(np.cross(n, up)); b = np.cross(n, a)
    for i in range(rays):
        z = np.sqrt(1 - (i + .5) / rays); r = np.sqrt(1 - z*z); t = i * GOLD
        ray = a*(r*np.cos(t)) + b*(r*np.sin(t)) + n*z
        clear = np.ones(len(p), F)
        for s in (.03, .07, .13, .22, .34):
            clear = np.minimum(clear, np.clip(f(p + n*.012 + ray*s) / (.55*s), 0, 1))
        out += (1 - clear)
    return out / rays

LIGHT = unit(vec(-.52, .74, .63)); GLINT = unit(vec(-.34, .48, .81))
def dot(a, b): return (a * b).sum(-1)
def pearl(n, v, hidden, eye):
    """UnwrapShaders.PEARL. n and v are in camera space."""
    facing = np.clip(dot(n, v), 0, 1); key = np.maximum(0, dot(n, LIGHT))
    sheen = np.maximum(0, dot(n, unit(LIGHT + v)))
    glint = np.maximum(0, dot(n, GLINT))
    c = lambda x: x[:, None]
    dark = vec(.047,.043,.068) + c(.047*key + .11*sheen**24 + .71*glint**135 + .046*(1-facing))
    m = c(.63*facing + .51*key)
    lit = vec(.52,.59,.79)*(1-m) + vec(.956,.967,1)*m
    lit = lit + c(.107*sheen**22) + vec(.027,.017,.014)*c(key) + vec(.18,.18,.21)*c((1-facing)**3)
    lit = lit + vec(.095,.041,.024)*c(np.maximum(0, -n[:, 1])*(.3 + .7*facing))
    lit = lit * (1 - c(hidden) * vec(.62,.55,.34))
    return np.where(eye[:, None], dark, lit)

def render(f, size, turned=None, smooth=3, fill=.955):
    """A transparent square picture, centred and scaled to the character's outline."""
    R = f.TILT if turned is None else turned
    N = size * smooth; far = 6.
    def shoot(cx, cy, half, N):
        g = (np.arange(N, dtype=F) + .5) / N * 2 - 1
        x, y = np.meshgrid(cx + g*half, cy - g*half)
        origin = vec(0, 0, far)
        ray = unit(np.stack([x, y, np.full_like(x, -far)], -1).reshape(-1, 3))
        o, d = origin @ R, ray @ R
        t = np.full(len(d), far - 1.6, F); live = np.arange(len(d)); hit = np.zeros(len(d), bool); eye = hit.copy()
        eyes = [vec(ex, ey, f.EYE_Z) for ex, ey in f.EYES]; er = vec(*f.EYE)
        def scene(p):
            body = f(p); e = np.full(len(p), 9, F)
            for c in eyes:
                q = (p - c) / er; k0 = np.linalg.norm(q, axis=-1); k1 = np.linalg.norm(q / er, axis=-1)
                e = np.minimum(e, k0*(k0-1)/np.maximum(k1, 1e-6))
            return body, e
        for _ in range(130):
            p = o + d[live]*t[live, None]
            body, e = scene(p); s = np.minimum(body, e)
            done = s < .0006
            hit[live[done]] = True; eye[live[done]] = e[done] <= body[done]
            t[live] += s * .7
            live = live[~done & (t[live] < far + 2)]
            if not len(live): break
        return o + d*t[:, None], -ray, hit, eye, x, y, eyes, er
    *_, hit, _, x, y, _, _ = shoot(0, 0, 1.35, 240)
    h = hit.reshape(240, 240); xs, ys = x[h], y[h]
    cx, cy = (xs.min()+xs.max())/2, (ys.min()+ys.max())/2
    half = max(np.ptp(xs), np.ptp(ys)) / 2 / fill
    p, v, hit, eye, _, _, eyes, er = shoot(cx, cy, half, N)
    P, V, E = p[hit], v[hit], eye[hit]
    n = slope(f, P)
    for c in eyes:
        near = E & (np.abs(P[:, 0] - c[0]) < er[0]*1.2)
        n[near] = unit((P[near] - c) / er**2)
    hidden = np.zeros(len(P), F); hidden[~E] = shade_in_creases(f, P[~E], n[~E])
    out = np.zeros((N*N, 4), F)
    out[hit, :3] = np.clip(pearl(n @ R.T, V, hidden, E), 0, 1); out[hit, 3] = 1
    out = out.reshape(size, smooth, size, smooth, 4).mean((1, 3))
    out[..., :3] /= np.maximum(out[..., 3:], 1e-6)
    return Image.fromarray((out*255 + .5).astype(np.uint8), 'RGBA')

if __name__ == '__main__':
    render(Phone(), 512).save('ripcord/src/main/res/drawable-nodpi/phone.png', optimize=True)
