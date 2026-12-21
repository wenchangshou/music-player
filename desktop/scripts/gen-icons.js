// Sculpted Apple-HIG Squircle Obsidian + Brushed Amber Gold Hi-Fi Turntable Icon Generator
const fs = require("fs");
const path = require("path");
const zlib = require("zlib");

function crc32(buf) {
  let c = 0xffffffff;
  for (let i = 0; i < buf.length; i++) {
    c ^= buf[i];
    for (let k = 0; k < 8; k++) c = (c >>> 1) ^ (0xedb88320 & -(c & 1));
  }
  return (c ^ 0xffffffff) >>> 0;
}

function pngChunk(type, data) {
  const len = Buffer.alloc(4);
  len.writeUInt32BE(data.length, 0);
  const t = Buffer.from(type, "ascii");
  const crc = Buffer.alloc(4);
  crc.writeUInt32BE(crc32(Buffer.concat([t, data])), 0);
  return Buffer.concat([len, t, data, crc]);
}

function encodePng(size, drawPixel) {
  const raw = Buffer.alloc(size * (size * 4 + 1));
  for (let y = 0; y < size; y++) {
    const row = y * (size * 4 + 1);
    raw[row] = 0;
    for (let x = 0; x < size; x++) {
      const [r, g, b, a] = drawPixel(x, y, size);
      const o = row + 1 + x * 4;
      raw[o] = Math.max(0, Math.min(255, Math.round(r)));
      raw[o + 1] = Math.max(0, Math.min(255, Math.round(g)));
      raw[o + 2] = Math.max(0, Math.min(255, Math.round(b)));
      raw[o + 3] = Math.max(0, Math.min(255, Math.round(a)));
    }
  }
  const ihdr = Buffer.alloc(13);
  ihdr.writeUInt32BE(size, 0);
  ihdr.writeUInt32BE(size, 4);
  ihdr[8] = 8; ihdr[9] = 6; ihdr[10] = 0; ihdr[11] = 0; ihdr[12] = 0;
  const idat = zlib.deflateSync(raw, { level: 9 });
  return Buffer.concat([
    Buffer.from([137, 80, 78, 71, 13, 10, 26, 10]),
    pngChunk("IHDR", ihdr),
    pngChunk("IDAT", idat),
    pngChunk("IEND", Buffer.alloc(0)),
  ]);
}

function distToSegment(px, py, ax, ay, bx, by) {
  const vx = bx - ax, vy = by - ay;
  const wx = px - ax, wy = py - ay;
  const c1 = vx * wx + vy * wy;
  if (c1 <= 0) return Math.hypot(px - ax, py - ay);
  const c2 = vx * vx + vy * vy;
  if (c2 <= c1) return Math.hypot(px - bx, py - by);
  const t = c1 / c2;
  return Math.hypot(px - (ax + t * vx), py - (ay + t * vy));
}

function drawAppIcon(x, y, size) {
  const nx = (x + 0.5) / size;
  const ny = (y + 0.5) / size;
  const dx0 = nx - 0.5;
  const dy0 = ny - 0.5;

  // Apple-style superellipse squircle
  const p = 5.0;
  const superR = Math.pow(Math.pow(Math.abs(dx0) / 0.46, p) + Math.pow(Math.abs(dy0) / 0.46, p), 1 / p);
  if (superR > 1.015) return [0, 0, 0, 0];
  const aa = superR > 0.985 ? Math.max(0, Math.min(1, (1.015 - superR) / 0.03)) : 1;

  // Deep anodized obsidian cabinet with top-left subtle studio light
  const light = Math.max(0, 1 - Math.hypot(nx - 0.25, ny - 0.18) * 1.15);
  let r = 13 + light * 18;
  let g = 16 + light * 21;
  let b = 23 + light * 26;

  // Subtle brushed gold inner bevel frame
  if (superR > 0.945) {
    const t = Math.min(1, (superR - 0.945) / 0.04);
    const bevel = 0.45 + 0.55 * (1 - ny);
    r = r * (1 - t * 0.65) + 216 * bevel * (t * 0.65);
    g = g * (1 - t * 0.65) + 168 * bevel * (t * 0.65);
    b = b * (1 - t * 0.65) + 92 * bevel * (t * 0.65);
  }

  // Vinyl platter centered slightly left so tonearm fits gracefully on the right
  const cx = 0.455, cy = 0.51;
  const dx = nx - cx, dy = ny - cy;
  const dist = Math.hypot(dx, dy);

  // Soft warm ambient halo under platter
  if (dist < 0.43) {
    const h = Math.pow(1 - dist / 0.43, 2) * 0.24;
    r += 212 * h; g += 163 * h; b += 89 * h;
  }

  // Metallic platter outer ring
  if (dist < 0.365) {
    const rim = 0.5 + 0.5 * Math.cos(Math.atan2(dy, dx) + 0.9);
    r = 34 + rim * 42; g = 39 + rim * 44; b = 48 + rim * 46;
  }

  // Jet-black grooved vinyl disc
  if (dist < 0.348) {
    const ang = Math.atan2(dy, dx);
    const groove = 0.5 + 0.5 * Math.sin(dist * 240);
    const lobe1 = Math.pow(Math.max(0, Math.cos(ang * 2 - 0.85)), 5);
    r = 11 + groove * 8 + lobe1 * 56;
    g = 13 + groove * 8 + lobe1 * 48;
    b = 18 + groove * 10 + lobe1 * 34;

    if (Math.abs(dist - 0.344) < 0.005) { r = 212; g = 166; b = 96; }

    // Brushed amber-gold center label
    if (dist < 0.132) {
      const sheen = 0.72 + 0.28 * Math.cos(ang - 0.7) * (dist / 0.132);
      const radial = 1 - (dist / 0.132) * 0.22;
      r = 228 * sheen * radial;
      g = 176 * sheen * radial;
      b = 94 * sheen * radial;
      if (Math.abs(dist - 0.130) < 0.005) { r = 250; g = 222; b = 165; }
    }
    // Center spindle hole
    if (dist < 0.032) {
      r = 12; g = 14; b = 19;
      if (Math.abs(dist - 0.030) < 0.006) { r = 240; g = 210; b = 150; }
    }
  }

  // Sculpted metallic tonearm on upper-right
  const px = 0.81, py = 0.23;
  const pivotD = Math.hypot(nx - px, ny - py);
  if (pivotD < 0.068) {
    r = 32; g = 37; b = 46;
    if (Math.abs(pivotD - 0.064) < 0.008) { r = 220; g = 175; b = 102; }
    if (pivotD < 0.028) { r = 232; g = 188; b = 112; }
  }
  const armMidX = 0.75, armMidY = 0.56;
  const armTipX = 0.675, armTipY = 0.675;
  const d1 = distToSegment(nx, ny, px, py, armMidX, armMidY);
  const d2 = distToSegment(nx, ny, armMidX, armMidY, armTipX, armTipY);
  const armD = Math.min(d1, d2);
  if (armD < 0.015) {
    const shade = 1 - armD / 0.015;
    r = 165 + shade * 78;
    g = 172 + shade * 72;
    b = 185 + shade * 60;
  }
  // Gold MC Cartridge head
  const cartD = distToSegment(nx, ny, 0.685, 0.658, 0.648, 0.712);
  if (cartD < 0.024) {
    r = 228; g = 178; b = 96;
  }

  return [r, g, b, aa * 255];
}

function drawTrayIcon(x, y, size) {
  const nx = (x + 0.5) / size;
  const ny = (y + 0.5) / size;
  const dist = Math.hypot(nx - 0.5, ny - 0.5);
  if (dist > 0.46) return [0, 0, 0, 0];
  const aa = dist > 0.42 ? Math.max(0, Math.min(1, (0.46 - dist) / 0.04)) : 1;
  let r = 18, g = 22, b = 30;
  if (dist > 0.37) { r = 224; g = 176; b = 98; }
  else if (dist < 0.20 && dist > 0.07) { r = 224; g = 176; b = 98; }
  return [r, g, b, aa * 255];
}

const outDir = path.join(__dirname, "..", "assets");
fs.mkdirSync(outDir, { recursive: true });
fs.writeFileSync(path.join(outDir, "icon.png"), encodePng(512, drawAppIcon));
fs.writeFileSync(path.join(outDir, "icon-tray.png"), encodePng(32, drawTrayIcon));
console.log("Generated sculpted desktop/assets/icon.png (512x512) and icon-tray.png (32x32)");
