<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { useUiStore } from '@/stores/ui'

const canvasRef = ref(null)
const ui = useUiStore()

let rafId = 0
let resizeObserver = null
let removeWindowListeners = null

// Shared 3D light direction: sunlit upper-left-front, deep chiaroscuro shadow on lower-right
const RAW_LX = -0.74
const RAW_LY = -0.36
const RAW_LZ = 0.56
const L_LEN = Math.hypot(RAW_LX, RAW_LY, RAW_LZ)
const LX = RAW_LX / L_LEN
const LY = RAW_LY / L_LEN
const LZ = RAW_LZ / L_LEN

const SIN_TILT = 0.27
const COS_TILT = Math.sqrt(1 - SIN_TILT * SIN_TILT)
const RING_EXTENT = 3.12

function createRng(seed) {
  let state = seed >>> 0
  return () => {
    state = (Math.imul(state, 1664525) + 1013904223) >>> 0
    return state / 4294967296
  }
}

function clamp01(v) {
  return v < 0 ? 0 : v > 1 ? 1 : v
}

function smoothstep(edge0, edge1, x) {
  const t = clamp01((x - edge0) / (edge1 - edge0))
  return t * t * (3 - 2 * t)
}

function fastHash2D(x, y) {
  let n = Math.imul(x, 374761393) + Math.imul(y, 668265263)
  n = (n ^ (n >>> 13)) >>> 0
  n = Math.imul(n, 1274126177) >>> 0
  return ((n ^ (n >>> 16)) >>> 0) / 4294967296 - 0.5
}

/**
 * Continuous radial optical depth across Saturn's ring plane (unit = globe radius).
 * Produces realistic C-ring veil, micro-banded B-ring, crisp Cassini Division,
 * A-ring with Encke Gap, fine F-ring, and fading outer gossamer mist.
 */
function ringOpticalDepth(r) {
  if (r < 1.23 || r > 3.06) return 0

  if (r < 1.50) {
    const t = (r - 1.23) / 0.27
    return (0.06 + 0.11 * smoothstep(0, 1, t)) * (0.85 + 0.15 * Math.sin(r * 135))
  }

  if (r < 1.95) {
    const t = (r - 1.50) / 0.45
    const envelope = Math.sin(t * Math.PI * 0.92 + 0.12)
    const micro =
      0.5 +
      0.24 * Math.sin(r * 165) +
      0.16 * Math.sin(r * 340 + 1.3) +
      0.10 * Math.sin(r * 620 + 0.7)
    return clamp01(0.32 + 0.54 * envelope * micro)
  }

  // Cassini Division (1.95 - 2.05)
  if (r < 2.05) {
    const wallLeft = 1 - smoothstep(1.946, 1.96, r)
    const wallRight = smoothstep(2.042, 2.056, r)
    return 0.015 + wallLeft * 0.22 + wallRight * 0.18
  }

  // A-Ring (2.05 - 2.41) with Encke Gap (2.305 - 2.328)
  if (r < 2.41) {
    const t = (r - 2.05) / 0.36
    const wave = 0.78 + 0.14 * Math.sin(r * 190) + 0.08 * Math.sin(r * 410)
    let tau = (0.48 - 0.18 * t) * wave
    if (r > 2.303 && r < 2.330) {
      const gapCenter = Math.abs(r - 2.3165) / 0.0135
      tau *= smoothstep(0.35, 1.0, gapCenter) * 0.85 + 0.02
    }
    return clamp01(tau)
  }

  // F-Ring filament (2.46 - 2.485)
  if (r > 2.456 && r < 2.488) {
    const d = Math.abs(r - 2.472) / 0.016
    return 0.34 * (1 - d * d)
  }

  // Outer gossamer mist dissolving softly into space (2.50 - 3.05)
  if (r >= 2.49) {
    const fade = 1 - smoothstep(2.49, 3.05, r)
    return 0.075 * fade * fade * (0.85 + 0.15 * Math.sin(r * 95))
  }

  return 0.015
}

/**
 * Raytraces an editorial chiaroscuro Saturn globe with Lommel-Seeliger planetary BRDF,
 * silky low-contrast zonal bands, exact 3D ring shadow on cloud tops, Fresnel limb glow,
 * and fine film grain.
 */
function createSaturnGlobeCanvas(size, dark) {
  const off = document.createElement('canvas')
  off.width = size
  off.height = size
  const octx = off.getContext('2d')
  const img = octx.createImageData(size, size)
  const data = img.data

  const half = size * 0.5
  const invR = 1 / (half - 2)
  const rayDenom = LY * COS_TILT - LZ * SIN_TILT

  for (let py = 0; py < size; py++) {
    const ny = (py - half) * invR
    const ny2 = ny * ny
    for (let px = 0; px < size; px++) {
      const nx = (px - half) * invR
      const r2 = nx * nx + ny2
      const idx = (py * size + px) * 4

      if (r2 > 1) {
        data[idx + 3] = 0
        continue
      }

      const nz = Math.sqrt(1 - r2)
      const edgeAA = 1 - smoothstep(0.985, 1.0, Math.sqrt(r2))

      // 3D Lommel-Seeliger gas-giant shading (velvety matte chiaroscuro)
      const mu0 = Math.max(0, nx * LX + ny * LY + nz * LZ)
      const ls = mu0 > 0 ? (mu0 / (mu0 + nz * 0.62)) * 1.48 : 0
      const shade = clamp01(ls * 0.68 + Math.pow(mu0, 0.72) * 0.42)

      // Subtle atmospheric latitude harmonics (editorial stone/pearl modulation, zero stripes)
      const lat = Math.asin(Math.max(-1, Math.min(1, ny)))
      const band =
        0.5 +
        0.042 * Math.sin(lat * 11 + 0.4) +
        0.026 * Math.cos(lat * 23 - 0.8) +
        0.016 * Math.sin(lat * 41 + nx * 0.12)

      // Physically exact 3D shadow cast by rings onto Saturn's cloud tops
      const tHit = -(ny * COS_TILT - nz * SIN_TILT) / rayDenom
      let ringShadow = 1
      if (tHit > 0) {
        const hx = nx + tHit * LX
        const hy = ny + tHit * LY
        const hz = nz + tHit * LZ
        const rHit = Math.hypot(hx, hy, hz)
        const tau = ringOpticalDepth(rHit)
        if (tau > 0) {
          ringShadow = 1 - Math.min(0.84, tau * 0.92)
        }
      }

      // Fresnel atmospheric rim bounce on sunlit crescent limb
      const fresnel = Math.pow(1 - nz, 3.1) * clamp01(mu0 * 1.35 + 0.14)
      const illum = clamp01(shade * ringShadow * (0.92 + band * 0.16) + fresnel * 0.24)
      const grain = fastHash2D(px, py) * 4.4

      let r
      let g
      let b
      if (dark) {
        // Dark mode (#191816 canvas): deep velvet obsidian night -> warm taupe -> luminous pearl crescent
        r = 25 + illum * 218 + fresnel * 14 + grain
        g = 24 + illum * 204 + fresnel * 8 + grain
        b = 22 + illum * 184 + grain
      } else {
        // Light mode (#FAF9F5 canvas): deep matte ink-charcoal shadow -> warm stone -> alabaster pearl
        const t = Math.pow(illum, 0.88)
        r = 32 + t * 214 + fresnel * 10 + grain
        g = 30 + t * 206 + fresnel * 6 + grain
        b = 27 + t * 194 + grain
      }

      data[idx] = clamp01(r / 255) * 255
      data[idx + 1] = clamp01(g / 255) * 255
      data[idx + 2] = clamp01(b / 255) * 255
      data[idx + 3] = Math.round(edgeAA * 255)
    }
  }

  octx.putImageData(img, 0, 0)
  return off
}

/**
 * Raytraces Saturn's optical rings into front & back offscreen canvases with exact
 * 3D cylindrical planet umbra shadow and subtle resonance shimmer.
 */
function createSaturnRingCanvases(sizeW, sizeH, dark) {
  const back = document.createElement('canvas')
  const front = document.createElement('canvas')
  back.width = front.width = sizeW
  back.height = front.height = sizeH

  const bctx = back.getContext('2d')
  const fctx = front.getContext('2d')
  const bImg = bctx.createImageData(sizeW, sizeH)
  const fImg = fctx.createImageData(sizeW, sizeH)
  const bData = bImg.data
  const fData = fImg.data

  const cx = sizeW * 0.5
  const cy = sizeH * 0.5
  const unitR = cx / RING_EXTENT

  for (let py = 0; py < sizeH; py++) {
    const v = (py - cy) / (unitR * SIN_TILT)
    const isBack = v < 0
    const qy = v * SIN_TILT
    const qz = v * COS_TILT
    const qyz2 = qy * qy + qz * qz

    for (let px = 0; px < sizeW; px++) {
      const u = (px - cx) / unitR
      const r = Math.hypot(u, v)
      const tau = ringOpticalDepth(r)
      if (tau <= 0.002) continue

      // 3D cylindrical umbra cast by Saturn onto ring plane
      const proj = -(u * LX + qy * LY + qz * LZ)
      let sunVisibility = 1
      if (proj > 0) {
        const d2 = u * u + qyz2 - proj * proj
        const distToAxis = Math.sqrt(d2 > 0 ? d2 : 0)
        if (distToAxis < 1.05) {
          sunVisibility = 0.08 + 0.92 * smoothstep(0.96, 1.05, distToAxis)
        }
      }

      // Resonance crest modulation for subtle warm bronze/terracotta shimmer
      const resonance = clamp01(0.5 + 0.5 * Math.sin(r * 210 + 0.5))
      // Smoothly feather the right outer wing so it melds behind the frosted login card
      const rightFeather = u > 1.75 ? 1 - 0.42 * smoothstep(1.75, 3.05, u) : 1
      const grain = fastHash2D(px, py) * 3.2

      let cr
      let cg
      let cb
      let alpha

      if (dark) {
        const light = sunVisibility * (0.72 + 0.28 * resonance)
        cr = 178 + light * 62 + resonance * 10 + grain
        cg = 166 + light * 60 + resonance * 4 + grain
        cb = 148 + light * 58 + grain
        alpha = clamp01(tau * (0.28 + 0.56 * sunVisibility) * rightFeather)
      } else {
        // Light mode (#FAF9F5): delicate warm graphite / sepia ink wash + subtle warm copper crest
        const shadowDarken = 1 - sunVisibility
        cr = 92 - shadowDarken * 54 + resonance * sunVisibility * 34 + grain
        cg = 82 - shadowDarken * 50 + resonance * sunVisibility * 16 + grain
        cb = 73 - shadowDarken * 44 + resonance * sunVisibility * 4 + grain
        alpha = clamp01(tau * (0.18 + 0.36 * sunVisibility + shadowDarken * 0.22) * rightFeather)
      }

      const target = isBack ? bData : fData
      const idx = (py * sizeW + px) * 4
      target[idx] = clamp01(cr / 255) * 255
      target[idx + 1] = clamp01(cg / 255) * 255
      target[idx + 2] = clamp01(cb / 255) * 255
      target[idx + 3] = Math.round(alpha * 255)
    }
  }

  bctx.putImageData(bImg, 0, 0)
  fctx.putImageData(fImg, 0, 0)
  return { back, front }
}

function buildMicroParticles() {
  const rng = createRng(20261125)
  const particles = []
  const total = 1600

  for (let i = 0; i < total; i++) {
    let r
    const roll = rng()
    if (roll < 0.26) {
      r = 1.505 + rng() * 0.44
    } else if (roll < 0.52) {
      r = 2.055 + rng() * 0.35
      if (r > 2.304 && r < 2.329) r = 2.06 + rng() * 0.22
    } else if (roll < 0.64) {
      r = rng() > 0.45 ? 2.46 + rng() * 0.025 : 1.25 + rng() * 0.24
    } else {
      // Extended right-sweeping gossamer micro-dust flowing into the left edge of .auth-card
      r = 2.48 + Math.pow(rng(), 0.78) * 0.84
    }

    let theta = rng() * Math.PI * 2
    if (r > 2.62 && rng() < 0.52) {
      theta = (rng() - 0.5) * 1.45
    }

    const highEnergy = rng() > 0.78
    particles.push({
      r,
      theta,
      omega: (0.11 / Math.pow(r, 1.5)) * (0.85 + rng() * 0.3),
      radialJitter: (rng() - 0.5) * 0.018,
      size: r > 2.5 ? 0.65 + rng() * 0.7 : 0.55 + rng() * 0.68,
      alpha: r > 2.6 ? 0.14 + rng() * 0.24 : 0.2 + rng() * 0.34,
      warm: highEnergy,
      ox: 0,
      oy: 0,
      vx: 0,
      vy: 0
    })
  }
  return particles
}

function buildStarlightMotes() {
  const rng = createRng(88421)
  const motes = []
  for (let i = 0; i < 42; i++) {
    motes.push({
      x: rng(),
      y: rng(),
      size: 0.65 + rng() * 0.65,
      alpha: 0.12 + rng() * 0.24,
      phase: rng() * Math.PI * 2,
      speed: 0.45 + rng() * 0.9
    })
  }
  return motes
}

onMounted(() => {
  const canvas = canvasRef.value
  if (!canvas) return
  const ctx = canvas.getContext('2d')
  if (!ctx) return

  const reducedMotion = window.matchMedia?.('(prefers-reduced-motion: reduce)').matches ?? false

  // Lazy-cached raytraced texture suites per theme so active theme renders immediately
  const texCache = { light: null, dark: null }
  function getThemeTextures(dark) {
    const key = dark ? 'dark' : 'light'
    if (!texCache[key]) {
      texCache[key] = {
        globe: createSaturnGlobeCanvas(420, dark),
        rings: createSaturnRingCanvases(1040, 340, dark)
      }
    }
    return texCache[key]
  }

  // Warm the active theme cache once on mount
  getThemeTextures(ui.isDark)

  const particles = buildMicroParticles()
  const starMotes = buildStarlightMotes()

  let width = 0
  let height = 0
  let dpr = 1

  let ptrX = -9999
  let ptrY = -9999
  let prevPtrX = -9999
  let prevPtrY = -9999
  let ptrSpeed = 0
  let ptrActive = false

  function updateSize() {
    const rect = canvas.getBoundingClientRect()
    width = Math.max(320, rect.width || window.innerWidth)
    height = Math.max(320, rect.height || window.innerHeight)
    dpr = Math.min(window.devicePixelRatio || 1, 2)
    canvas.width = Math.round(width * dpr)
    canvas.height = Math.round(height * dpr)
  }

  function handlePointerMove(clientX, clientY) {
    const rect = canvas.getBoundingClientRect()
    const nx = clientX - rect.left
    const ny = clientY - rect.top
    ptrSpeed = ptrActive ? Math.hypot(nx - prevPtrX, ny - prevPtrY) : 0
    prevPtrX = ptrX = nx
    prevPtrY = ptrY = ny
    ptrActive = true
  }

  function onMouseMove(e) {
    handlePointerMove(e.clientX, e.clientY)
  }

  function onTouchMove(e) {
    if (e.touches && e.touches.length > 0) {
      handlePointerMove(e.touches[0].clientX, e.touches[0].clientY)
    }
  }

  function onPointerLeave() {
    ptrActive = false
    ptrSpeed = 0
  }

  window.addEventListener('mousemove', onMouseMove, { passive: true })
  window.addEventListener('touchmove', onTouchMove, { passive: true })
  window.addEventListener('mouseleave', onPointerLeave)
  window.addEventListener('touchend', onPointerLeave)
  window.addEventListener('blur', onPointerLeave)
  removeWindowListeners = () => {
    window.removeEventListener('mousemove', onMouseMove)
    window.removeEventListener('touchmove', onTouchMove)
    window.removeEventListener('mouseleave', onPointerLeave)
    window.removeEventListener('touchend', onPointerLeave)
    window.removeEventListener('blur', onPointerLeave)
  }

  updateSize()
  resizeObserver = new ResizeObserver(updateSize)
  resizeObserver.observe(canvas)

  // 6 tone buckets for batched fillRect rendering
  const buckets = Array.from({ length: 6 }, () => [])

  function drawMicroBucketedParticles(list, dark) {
    for (let b = 0; b < 6; b++) buckets[b].length = 0

    for (const pt of list) {
      if (pt.warm) {
        const tier = pt.disp > 8 ? 5 : pt.alpha > 0.34 ? 4 : 3
        buckets[tier].push(pt)
      } else {
        const tier = pt.disp > 8 ? 2 : pt.alpha > 0.3 ? 1 : 0
        buckets[tier].push(pt)
      }
    }

    const styles = dark
      ? [
          'rgba(226, 214, 196, 0.26)',
          'rgba(238, 228, 212, 0.44)',
          'rgba(248, 240, 228, 0.72)',
          'rgba(218, 134, 102, 0.28)',
          'rgba(228, 146, 114, 0.48)',
          'rgba(242, 168, 136, 0.78)'
        ]
      : [
          'rgba(58, 52, 46, 0.24)',
          'rgba(44, 39, 34, 0.42)',
          'rgba(28, 25, 22, 0.68)',
          'rgba(182, 92, 62, 0.26)',
          'rgba(198, 98, 66, 0.44)',
          'rgba(217, 119, 87, 0.72)'
        ]

    for (let b = 0; b < 6; b++) {
      const group = buckets[b]
      if (group.length === 0) continue
      ctx.fillStyle = styles[b]
      for (const pt of group) {
        const s = pt.size
        ctx.fillRect(pt.x - s * 0.5, pt.y - s * 0.5, s, s)
      }
    }
  }

  let lastTime = performance.now()

  function renderFrame(now) {
    const dt = Math.min(0.05, Math.max(0.001, (now - lastTime) / 1000))
    lastTime = now
    const elapsed = now * 0.001
    const dark = ui.isDark
    const tex = getThemeTextures(dark)

    ctx.setTransform(dpr, 0, 0, dpr, 0, 0)
    ctx.clearRect(0, 0, width, height)

    const isDesktop = width >= 960
    const cx = isDesktop ? width * 0.30 : width * 0.50
    const cy = isDesktop ? height * 0.52 : height * 0.28
    const R = isDesktop
      ? Math.min(width * 0.165, height * 0.245)
      : Math.min(width * 0.25, height * 0.16)
    const rot = -0.24

    // Whisper-soft gallery atmosphere around planet center
    const aura = ctx.createRadialGradient(cx, cy, R * 0.45, cx, cy, R * 3.1)
    if (dark) {
      aura.addColorStop(0, 'rgba(224, 133, 103, 0.065)')
      aura.addColorStop(0.5, 'rgba(180, 152, 120, 0.025)')
      aura.addColorStop(1, 'rgba(25, 24, 22, 0)')
    } else {
      aura.addColorStop(0, 'rgba(196, 156, 124, 0.065)')
      aura.addColorStop(0.5, 'rgba(150, 132, 114, 0.025)')
      aura.addColorStop(1, 'rgba(250, 249, 245, 0)')
    }
    ctx.fillStyle = aura
    ctx.fillRect(0, 0, width, height)

    // Subtle deep-field pinpricks
    ctx.fillStyle = dark ? 'rgba(242, 238, 230, 0.24)' : 'rgba(64, 58, 52, 0.18)'
    for (const st of starMotes) {
      const twinkle = reducedMotion ? 1 : 0.72 + 0.28 * Math.sin(elapsed * st.speed + st.phase)
      ctx.globalAlpha = st.alpha * twinkle
      ctx.fillRect(st.x * width, st.y * height, st.size, st.size)
    }
    ctx.globalAlpha = 1

    // Update 1,600 Keplerian micro-dust particles + mouse fluid scatter physics
    const cosR = Math.cos(rot)
    const sinR = Math.sin(rot)
    const REPEL_RADIUS = 140

    const backParticles = []
    const frontParticles = []

    for (const p of particles) {
      if (!reducedMotion) {
        p.theta = (p.theta + p.omega * dt) % (Math.PI * 2)
      }

      const rScaled = (p.r + p.radialJitter) * R
      const lx = Math.cos(p.theta) * rScaled
      const ly = Math.sin(p.theta) * rScaled * SIN_TILT
      const sx = cx + lx * cosR - ly * sinR
      const sy = cy + lx * sinR + ly * cosR

      if (ptrActive) {
        const px = sx + p.ox
        const py = sy + p.oy
        const dx = px - ptrX
        const dy = py - ptrY
        const dist = Math.hypot(dx, dy)
        if (dist < REPEL_RADIUS && dist > 0.001) {
          const nx = dx / dist
          const ny = dy / dist
          const falloff = Math.pow(1 - dist / REPEL_RADIUS, 1.75)
          const impulse = falloff * (2.3 + Math.min(ptrSpeed, 30) * 0.075)
          // Radial outward push + subtle tangential swirl shear like brushed cosmic dust
          p.vx += (nx - ny * 0.25) * impulse
          p.vy += (ny + nx * 0.25) * impulse
        }
      }

      // Hooke spring elasticity + damping back onto ring track
      p.vx = (p.vx - p.ox * 0.028) * 0.88
      p.vy = (p.vy - p.oy * 0.028) * 0.88
      p.ox += p.vx
      p.oy += p.vy

      const disp = Math.hypot(p.ox, p.oy)
      const item = {
        x: sx + p.ox,
        y: sy + p.oy,
        size: p.size * (1 + Math.min(0.45, disp * 0.009)),
        alpha: p.alpha,
        warm: p.warm,
        disp
      }

      if (Math.sin(p.theta) < 0) {
        backParticles.push(item)
      } else {
        frontParticles.push(item)
      }
    }

    ptrSpeed *= 0.82

    const ringHalfW = RING_EXTENT * R
    const ringHalfH = (tex.rings.back.height / tex.rings.back.width) * ringHalfW

    // 1. Back half of raytraced rings + back micro-dust
    ctx.save()
    ctx.translate(cx, cy)
    ctx.rotate(rot)
    ctx.drawImage(tex.rings.back, -ringHalfW, -ringHalfH, ringHalfW * 2, ringHalfH * 2)
    ctx.restore()

    drawMicroBucketedParticles(backParticles, dark)

    // 2. Raytraced oblate chiaroscuro Saturn globe
    ctx.save()
    ctx.translate(cx, cy)
    ctx.rotate(rot)
    ctx.scale(1, 0.925)
    ctx.drawImage(tex.globe, -R, -R, R * 2, R * 2)
    ctx.restore()

    // 3. Front half of raytraced rings
    ctx.save()
    ctx.translate(cx, cy)
    ctx.rotate(rot)
    ctx.drawImage(tex.rings.front, -ringHalfW, -ringHalfH, ringHalfW * 2, ringHalfH * 2)
    ctx.restore()

    // 4. Front half & outer right-wing interactive micro-dust (crosses into card left edge)
    drawMicroBucketedParticles(frontParticles, dark)

    rafId = window.requestAnimationFrame(renderFrame)
  }

  rafId = window.requestAnimationFrame(renderFrame)
})

onBeforeUnmount(() => {
  if (rafId) window.cancelAnimationFrame(rafId)
  if (resizeObserver) resizeObserver.disconnect()
  if (removeWindowListeners) removeWindowListeners()
})
</script>

<template>
  <canvas ref="canvasRef" class="space-canvas" aria-hidden="true"></canvas>
</template>

<style scoped>
.space-canvas {
  position: absolute;
  inset: 0;
  width: 100%;
  height: 100%;
  z-index: 0;
  pointer-events: none;
  display: block;
}
</style>
