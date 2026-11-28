// SPDX-License-Identifier: MPL-2.0
// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.
package io.github.saltreactor.host

import org.jetbrains.skia.BlendMode
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Image
import org.jetbrains.skia.Paint
import org.jetbrains.skia.PaintMode
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import org.jetbrains.skia.VertexMode
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin

internal const val CORE_RADIUS = 15
private const val TICKS = 80
private const val CAP_DOT_STEPS = 8
private const val TWO_PI = 2 * PI

private const val CAMERA_YAW = -.32f
private const val CAMERA_TILT = .39f
private const val MAX_ROD_HEIGHT = 8f
private const val MIN_ROD_HEIGHT = .08f
private const val ROD_HALF_WIDTH = .44f
private const val SLOT_HALF_WIDTH = .5f - ROD_HALF_WIDTH
private const val SLOT_HALF_LENGTH = .38f
private const val SLOT_VERTICES = 12
private const val FACE_GLOW_HEIGHT = 1.65f // World units above the slit, not a fraction of rod height.
private const val FACE_GLOW_TINT = 0x45CDFF
private const val FACE_VERTICES = 2 * 6 // Lit base and unlit upper face.
private const val CAP_VERTICES = 6 + 4 * 6 + CAP_DOT_STEPS * 3
private const val MESH_SAMPLES = 2
private const val MAX_MESH_SAMPLE_PIXELS = 4_194_304L
private val ca = cos(CAMERA_YAW)
private val sa = sin(CAMERA_YAW)
private val st = sin(CAMERA_TILT)
private val ct = cos(CAMERA_TILT)

internal data class ReactorFrame(
    val lifts: FloatArray = FloatArray(BAND_COUNT),
    val gapExposure: FloatArray = FloatArray(BAND_COUNT)
)

private class Rod(val x: Int, val z: Int, val band: Int, val capColor: Int) {
    val across = x * ca - z * sa
    val depth = x * sa + z * ca
    // The two visible faces border the slots towards +Z and -X.
    val frontBand = bandAt(x, z + 1)
    val rightBand = bandAt(x + 1, z)
    private val leftBand = bandAt(x - 1, z)
    private val backBand = bandAt(x, z - 1)
    val frontGlow = cherenkovFaceGlow(frontBand >= 0, rightBand >= 0, leftBand >= 0)
    val leftGlow = cherenkovFaceGlow(leftBand >= 0, frontBand >= 0, backBand >= 0)
}

internal class FaceGlow(val start: Float, val end: Float)

private val sharedGlow = FaceGlow(.68f, .68f)
private val exposedBoth = FaceGlow(.40f, .40f)
private val exposedAtA = FaceGlow(.36f, .24f)
private val exposedAtB = FaceGlow(.24f, .36f)

// Diffuse spill lights the whole face. A single side seam gives it a gentle bias,
// not a narrow bright edge; two seams fill the centre rather than drawing two lobes.
internal fun cherenkovFaceGlow(sharedSlot: Boolean, seamAtA: Boolean, seamAtB: Boolean): FaceGlow? = when {
    sharedSlot -> sharedGlow
    seamAtA && seamAtB -> exposedBoth
    seamAtA -> exposedAtA
    seamAtB -> exposedAtB
    else -> null
}

private class SlotAxis(val dx: Float, val dy: Float) {
    private val length = hypot(dx, dy)
    val normalX = -dy / length
    val normalY = dx / length
    val projectedHalfWidth = SLOT_HALF_WIDTH * st / length
}

private class FloorSlot(x: Float, z: Float, val axis: SlotAxis, val bandA: Int, val bandB: Int) {
    val across = x * ca - z * sa
    val depth = x * sa + z * ca
}

// Geometry, palette and camera adapted from reactor-webgl (MIT; see THIRD_PARTY_NOTICES.md).
private val rods = buildList {
    for (x in -CORE_RADIUS..CORE_RADIUS) for (z in -CORE_RADIUS..CORE_RADIUS) {
        val band = bandAt(x, z)
        if (band < 0) continue
        val seed = abs(sin(x * 127.1 + z * 311.7))
        val across = (x * ca - z * sa + CORE_RADIUS) / (2f * CORE_RADIUS)
        val cap = mixColor(0x4BB1D7, 0xA585DE, across.coerceIn(0f, 1f))
        add(Rod(x, z, band, mixColor(cap, 0xD2E6FF, (seed * .17).toFloat())))
    }
}

private fun bandAt(x: Int, z: Int) = CORE_RADII_SQUARED.binarySearch(x * x + z * z)

private val sortedRods = rods.sortedBy(Rod::depth)
private val floorSlots = buildList {
    val alongX = SlotAxis(ca, sa * st)
    val alongZ = SlotAxis(-sa, ca * st)
    for (rod in rods) {
        val x = rod.x
        val z = rod.z
        // Only seams shared by two rods, not the perimeter or a continuous luminous floor.
        if (rod.rightBand >= 0) add(FloorSlot(x + .5f, z.toFloat(), alongZ, rod.band, rod.rightBand))
        if (rod.frontBand >= 0) add(FloorSlot(x.toFloat(), z + .5f, alongX, rod.band, rod.frontBand))
    }
}

internal val controlRodCount: Int get() = rods.size

// Linear for quieter bands, then smoothly approaches the limit without flattening strong peaks.
internal fun rodResponse(drive: Float): Float {
    val knee = .60f
    if (drive <= knee) return drive.coerceAtLeast(0f)
    val excess = drive - knee
    return knee + excess / (1f + excess / (1f - knee))
}

// Lift uncovers a light at the base; a small opening already exposes part of the source.
internal fun cherenkovExposure(height: Float): Float {
    val lift = height.coerceIn(0f, 1f)
    val opening = .09f
    return .82f * ((1f + opening) * lift / (lift + opening)) + .18f * lift
}

internal fun cherenkovFaceFalloff(heightAboveBase: Float): Float =
    (1f - heightAboveBase / FACE_GLOW_HEIGHT).coerceIn(0f, 1f)

/** One depth-sorted mesh with local subpixel coverage, separate from the native rings. */
internal class ReactorScene : AutoCloseable {
    private val vertexCount = TICKS * 6 + floorSlots.size * SLOT_VERTICES +
        controlRodCount * (CAP_VERTICES + 2 * FACE_VERTICES)
    private val positions = FloatArray(vertexCount * 2)
    private val colors = IntArray(vertexCount)
    private val exposure = FloatArray(BAND_COUNT)
    private val rodHeight = FloatArray(BAND_COUNT)
    private val cornerX = FloatArray(4)
    private val cornerY = FloatArray(4)
    private val capX = FloatArray(4)
    private val capY = FloatArray(4)
    private val tickAngles = circle(TICKS)
    private val tickEnds = circle(TICKS, .034)
    private val dotAngles = circle(CAP_DOT_STEPS)
    private val paint = Paint()
    private val ringPaint = Paint().apply {
        isAntiAlias = true
        mode = PaintMode.STROKE
    }
    private var index = 0
    private var scale = 1f
    private var centerX = 0f
    private var centerY = 0f
    private var preparedFrame: ReactorFrame? = null
    private var preparedWidth = 0f
    private var preparedHeight = 0f
    private var preparedDensity = 0f
    private var preparedGapLight = false
    private var meshSurface: Surface? = null
    private var meshImage: Image? = null
    private var meshDestination = Rect.makeWH(0f, 0f)
    private var meshSource = Rect.makeWH(0f, 0f)

    fun draw(canvas: Canvas, width: Float, height: Float, density: Float, frame: ReactorFrame, gapLight: Boolean) {
        if (width <= 0 || height <= 0) return
        val fitHeight = 37f * st + MAX_ROD_HEIGHT * ct + 3.2f
        scale = minOf(width / 40f, height / fitHeight)
        centerX = width * .5f
        centerY = height * .5f + MAX_ROD_HEIGHT * ct * scale * .5f
        drawRings(canvas)
        // The host may repaint this panel for other animations without new spectrum data.
        if (frame !== preparedFrame || width != preparedWidth || height != preparedHeight ||
            density != preparedDensity || gapLight != preparedGapLight) {
            prepareMesh(frame, minOf(.66f * density, .85f), gapLight)
            rasterizeMesh(width, height)
            preparedFrame = frame
            preparedWidth = width
            preparedHeight = height
            preparedDensity = density
            preparedGapLight = gapLight
        }
        val image = meshImage
        if (image != null) {
            // At an exact 2:1 ratio this blends each block of four subpixel samples.
            canvas.drawImageRect(image, meshSource, meshDestination, SamplingMode.LINEAR, null, true)
        } else {
            drawMesh(canvas)
        }
    }

    private fun drawMesh(canvas: Canvas) {
        canvas.drawVertices(VertexMode.TRIANGLES, positions, colors, null, null, BlendMode.DST, paint)
    }

    private fun rasterizeMesh(width: Float, height: Float) {
        // Crop horizontally to the mesh, keep an integer-pixel origin, and cap native memory.
        val left = floor(maxOf(0f, centerX - 18f * scale))
        val right = ceil(minOf(width, centerX + 18f * scale))
        val meshWidth = (right - left).toInt()
        val meshHeight = ceil(height).toInt()
        meshImage?.close()
        meshImage = null
        if (meshWidth.toLong() * meshHeight > MAX_MESH_SAMPLE_PIXELS / (MESH_SAMPLES * MESH_SAMPLES)) {
            meshSurface?.close()
            meshSurface = null
            return
        }
        val sampleWidth = meshWidth * MESH_SAMPLES
        val sampleHeight = meshHeight * MESH_SAMPLES
        val surface = meshSurface?.takeIf { it.width == sampleWidth && it.height == sampleHeight }
            ?: run {
                meshSurface?.close()
                meshSurface = null
                Surface.makeRasterN32Premul(sampleWidth, sampleHeight).also { meshSurface = it }
            }
        val sampled = surface.canvas
        sampled.clear(0)
        sampled.save()
        try {
            sampled.scale(MESH_SAMPLES.toFloat(), MESH_SAMPLES.toFloat())
            sampled.translate(-left, 0f)
            drawMesh(sampled)
        } finally {
            sampled.restore()
        }
        meshSource = Rect.makeWH(sampleWidth.toFloat(), sampleHeight.toFloat())
        meshDestination = Rect.makeXYWH(left, 0f, meshWidth.toFloat(), meshHeight.toFloat())
        meshImage = surface.makeImageSnapshot()
    }

    private fun drawRings(canvas: Canvas) {
        canvas.save()
        try {
            canvas.translate(centerX, centerY)
            canvas.scale(scale, st * scale)
            ring(canvas, 16.5f, 1.45f, 0x111326)
            ring(canvas, 16.72f, .20f, 0x5A79AE)
            ring(canvas, 16.0f, .13f, 0x6CA3D5)
            ring(canvas, 18.05f, .10f, 0x5C5687)
        } finally {
            canvas.restore()
        }
    }

    private fun ring(canvas: Canvas, radius: Float, width: Float, color: Int) {
        ringPaint.color = OPAQUE or color
        ringPaint.strokeWidth = width
        canvas.drawCircle(0f, 0f, radius, ringPaint)
    }

    private fun prepareMesh(frame: ReactorFrame, featherPixels: Float, gapLight: Boolean) {
        for (i in rodHeight.indices) {
            val lift = rodResponse(frame.lifts[i])
            exposure[i] = if (gapLight) frame.gapExposure[i] else 0f
            rodHeight[i] = (MIN_ROD_HEIGHT + (MAX_ROD_HEIGHT - MIN_ROD_HEIGHT) * lift) * ct * scale
        }
        val inset = (1f - featherPixels / scale).coerceIn(.70f, .96f)
        for (i in 0..3) {
            val x = if (i == 0 || i == 3) -ROD_HALF_WIDTH else ROD_HALF_WIDTH
            val z = if (i < 2) -ROD_HALF_WIDTH else ROD_HALF_WIDTH
            cornerX[i] = (x * ca - z * sa) * scale
            cornerY[i] = (x * sa + z * ca) * st * scale
            capX[i] = cornerX[i] * inset
            capY[i] = cornerY[i] * inset
        }
        index = 0
        for (i in 0 until TICKS) tick(i)
        if (gapLight) {
            for (slot in floorSlots) drawSlot(slot)
        } else {
            skipVertices(floorSlots.size * SLOT_VERTICES)
        }
        // Seam emitters remain on the ground plane, occluded by solid rods.
        // Blue reflections are shaded on the rod faces in the same depth-sorted pass.
        for (rod in sortedRods) prism(rod)
    }

    private fun drawSlot(slot: FloorSlot) {
        val strength = slotEmission(slot.bandA, slot.bandB)
        if (strength <= 0f) {
            skipVertices(SLOT_VERTICES)
            return
        }
        val axis = slot.axis
        val x = centerX + slot.across * scale
        val y = centerY + slot.depth * st * scale
        val dx = axis.dx * SLOT_HALF_LENGTH * scale
        val dy = axis.dy * SLOT_HALF_LENGTH * scale
        // Approximate subpixel coverage without supersampling: keep a fixed cross-section,
        // dimming the soft edge when the projected physical slot is less than one pixel wide.
        val projected = axis.projectedHalfWidth * scale
        val footprint = maxOf(projected, .70f)
        val coverage = (1.85f * projected / footprint).coerceAtMost(1f)
        val light = ((255f * coverage * strength).toInt() shl 24) or 0x79F1FF
        for (side in -1..1 step 2) {
            val nx = side * axis.normalX * footprint
            val ny = side * axis.normalY * footprint
            vertex(x - dx, y - dy, light)
            vertex(x + dx, y + dy, light)
            vertex(x + dx + nx, y + dy + ny, 0)
            vertex(x - dx, y - dy, light)
            vertex(x + dx + nx, y + dy + ny, 0)
            vertex(x - dx + nx, y - dy + ny, 0)
        }
    }

    private fun skipVertices(count: Int) {
        // Degenerate triangles preserve offsets in the preallocated batch.
        positions.fill(0f, 2 * index, 2 * (index + count))
        index += count
    }

    private fun prism(rod: Rod) {
        val x = centerX + rod.across * scale
        val base = centerY + rod.depth * st * scale
        val y = base - rodHeight[rod.band]
        // Keep the metal at a steady brightness. Only Cherenkov reflection lights it.
        val cap = OPAQUE or rod.capColor
        val front = OPAQUE or mixColor(0x10142D, cap, .50f)
        val left = OPAQUE or mixColor(0x10142D, cap, .30f)
        side(x, y, base, 2, 3, front, rod.frontGlow, exposure[rod.band])
        side(x, y, base, 3, 0, left, rod.leftGlow, exposure[rod.band])
        quad(x + capX[0], y + capY[0], x + capX[1], y + capY[1],
            x + capX[2], y + capY[2], x + capX[3], y + capY[3], cap)
        for (a in 0..3) {
            val b = (a + 1) and 3
            vertex(x + capX[a], y + capY[a], cap)
            vertex(x + capX[b], y + capY[b], cap)
            vertex(x + cornerX[b], y + cornerY[b], 0)
            vertex(x + capX[a], y + capY[a], cap)
            vertex(x + cornerX[b], y + cornerY[b], 0)
            vertex(x + cornerX[a], y + cornerY[a], 0)
        }
        val led = OPAQUE or 0x6C7D8F
        val rx = scale * .12f
        val ry = rx * st
        for (i in 0 until CAP_DOT_STEPS) {
            val a = 2 * i
            val b = a + 2
            vertex(x, y, led)
            vertex(x + dotAngles[a] * rx, y + dotAngles[a + 1] * ry, led)
            vertex(x + dotAngles[b] * rx, y + dotAngles[b + 1] * ry, led)
        }
    }

    private fun slotEmission(a: Int, b: Int): Float {
        if (b < 0) return 0f
        return .72f * maxOf(exposure[a], exposure[b]) + .28f * minOf(exposure[a], exposure[b])
    }

    private fun reflected(surface: Int, strength: Float) =
        if (strength == 0f) surface else OPAQUE or mixColor(surface, FACE_GLOW_TINT, strength)

    private fun side(x: Float, top: Float, base: Float, a: Int, b: Int, surface: Int,
                     glow: FaceGlow?, light: Float) {
        val startX = x + cornerX[a]
        val endX = x + cornerX[b]
        val startY = cornerY[a]
        val endY = cornerY[b]
        if (glow == null || light <= 0f) {
            quad(startX, top + startY, endX, top + endY, endX, base + endY, startX, base + startY, surface)
            skipVertices(FACE_VERTICES - 6)
            return
        }

        // The same world height fades to zero regardless of how high the top cap travels.
        val unitRise = ct * scale
        val fade = maxOf(top, base - FACE_GLOW_HEIGHT * unitRise)
        val fadeLight = cherenkovFaceFalloff((base - top) / unitRise)
        quad(startX, top + startY, endX, top + endY, endX, fade + endY, startX, fade + startY, surface)
        val lightA = light * glow.start
        val lightB = light * glow.end
        val upperA = reflected(surface, lightA * fadeLight)
        val upperB = reflected(surface, lightB * fadeLight)
        val lowerA = reflected(surface, lightA)
        val lowerB = reflected(surface, lightB)
        vertex(startX, fade + startY, upperA)
        vertex(endX, fade + endY, upperB)
        vertex(endX, base + endY, lowerB)
        vertex(startX, fade + startY, upperA)
        vertex(endX, base + endY, lowerB)
        vertex(startX, base + startY, lowerA)
    }

    private fun tick(i: Int) {
        val ac = tickAngles[i * 2]
        val az = tickAngles[i * 2 + 1]
        val bc = tickEnds[i * 2]
        val bz = tickEnds[i * 2 + 1]
        val major = i % 5 == 0
        val tint = mixColor(0x73DBF4, 0xCE97FF, (ac * ca - az * sa + 1f) * .5f)
        val color = OPAQUE or mixColor(0x344263, tint, if (major) .80f else .40f)
        val inner = if (major) 16.94f else 17.24f
        val outer = 17.70f
        quad(xAt(ac * inner, az * inner), yAt(ac * inner, az * inner),
            xAt(bc * inner, bz * inner), yAt(bc * inner, bz * inner),
            xAt(bc * outer, bz * outer), yAt(bc * outer, bz * outer),
            xAt(ac * outer, az * outer), yAt(ac * outer, az * outer), color)
    }

    private fun quad(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float, dx: Float, dy: Float, color: Int) {
        vertex(ax, ay, color); vertex(bx, by, color); vertex(cx, cy, color)
        vertex(ax, ay, color); vertex(cx, cy, color); vertex(dx, dy, color)
    }

    private fun vertex(x: Float, y: Float, color: Int) {
        positions[2 * index] = x
        positions[2 * index + 1] = y
        colors[index++] = color
    }

    private fun xAt(x: Float, z: Float) = centerX + (x * ca - z * sa) * scale
    private fun yAt(x: Float, z: Float) = centerY + (x * sa + z * ca) * st * scale

    override fun close() {
        meshImage?.close()
        meshSurface?.close()
        paint.close()
        ringPaint.close()
    }
}

private const val OPAQUE = -0x1000000

private fun circle(steps: Int, offset: Double = 0.0) = FloatArray((steps + 1) * 2) {
    val a = it / 2 * TWO_PI / steps + offset
    (if (it % 2 == 0) cos(a) else sin(a)).toFloat()
}

private fun mixColor(from: Int, to: Int, fraction: Float): Int {
    fun channel(shift: Int): Int {
        val a = from shr shift and 255
        val b = to shr shift and 255
        return (a + (b - a) * fraction).toInt()
    }
    return (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
}
