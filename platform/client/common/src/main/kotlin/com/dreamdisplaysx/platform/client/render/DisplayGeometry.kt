package com.dreamdisplaysx.platform.client.render

import com.dreamdisplaysx.api.display.geometry.AffineDecomposition
import com.dreamdisplaysx.api.display.geometry.AffineTransform
import com.dreamdisplaysx.api.display.geometry.BoxRayHit
import com.dreamdisplaysx.api.display.geometry.DisplayGeometry as PublicDisplayGeometry
import com.dreamdisplaysx.api.display.model.property.DisplayFacing
import com.mojang.blaze3d.vertex.PoseStack
import net.minecraft.core.BlockPos
import org.joml.Quaternionf
//? if <1.19.3 {
import com.dreamdisplaysx.platform.client.render.compat.mulPose
import com.dreamdisplaysx.platform.client.render.compat.translate
//?}
import kotlin.math.max
import kotlin.math.min

/**
 * Pose-stack math for positioning a display quad in the world: facing-dependent translation,
 * rotation, and scaling. Extracted from [ScreenRenderer] so the renderer only sequences draws.
 *
 * Also owns the block-space bounding-box math (containment and distance) shared by display logic.
 */
internal object DisplayGeometry {
    /** Inclusive far corner of a screen anchored at ([x], [y], [z]) facing [facing]. */
    private inline fun <T> withBounds(
        x: Int, y: Int, z: Int, width: Int, height: Int, facing: DisplayFacing, depth: Int = 1,
        block: (maxX: Int, maxY: Int, maxZ: Int) -> T,
    ): T {
        var maxX = x
        var maxZ = z
        var maxY = y + height - 1
        when (facing) {
            DisplayFacing.NORTH, DisplayFacing.SOUTH -> { maxX += width - 1; maxZ += depth - 1 }
            DisplayFacing.EAST, DisplayFacing.WEST -> { maxZ += width - 1; maxX += depth - 1 }
            DisplayFacing.UP, DisplayFacing.DOWN -> { maxX += width - 1; maxZ += height - 1; maxY = y + depth - 1 }
        }
        return block(maxX, maxY, maxZ)
    }

    /** Returns true if [pos] falls within the block bounding box of the described screen. */
    fun isInBounds(
        pos: BlockPos, x: Int, y: Int, z: Int, width: Int, height: Int, facing: DisplayFacing, depth: Int = 1,
    ): Boolean = PublicDisplayGeometry.isInBounds(pos.x, pos.y, pos.z, x, y, z, width, height, facing, depth)

    /** Returns the shortest Euclidean distance from [pos] to any block in the described screen's bounding box. */
    fun distanceTo(
        pos: BlockPos, x: Int, y: Int, z: Int, width: Int, height: Int, facing: DisplayFacing, depth: Int = 1,
    ): Double = PublicDisplayGeometry.distanceTo(pos.x, pos.y, pos.z, x, y, z, width, height, facing, depth)

    /**
     * Shortest distance from a world point to a ship-anchored screen, delegating to the api so the
     * shared block-space math stays in one place.
     *
     * The screen's box is in structure space, so a raw comparison against a world position reports a
     * ship that has moved as "very far". The api helper maps the observer back through the inverse
     * transform first and falls back to the structure-space result when there is no inverse.
     */
    fun distanceToOnShip(
        x: Double, y: Double, z: Double, transform: AffineTransform,
        minX: Int, minY: Int, minZ: Int, width: Int, height: Int, facing: DisplayFacing, depth: Int = 1,
    ): Double = PublicDisplayGeometry.distanceToOnShip(
        x, y, z, transform, minX, minY, minZ, width, height, facing, depth,
    )

    /**
     * Where a look ray enters a ship-anchored screen's box, in world space, or `null` on a miss.
     *
     * Delegates to the api so the slab test lives next to the rest of the block-space math and stays
     * unit-testable off-device. The service cannot use a world-space block clip for this: on an
     * assembled hull the blocks live in the shipyard, so `Level.clip` misses the display entirely.
     */
    fun rayHitOnShip(
        originX: Double, originY: Double, originZ: Double,
        dirX: Double, dirY: Double, dirZ: Double,
        transform: AffineTransform,
        minX: Int, minY: Int, minZ: Int, width: Int, height: Int, facing: DisplayFacing, depth: Int = 1,
        maxDistance: Double = Double.MAX_VALUE,
    ): BoxRayHit? = PublicDisplayGeometry.rayHitOnShip(
        originX, originY, originZ, dirX, dirY, dirZ,
        transform, minX, minY, minZ, width, height, facing, depth, maxDistance,
    )

    /**
     * World-space center and orientation basis for a screen anchored at ([x], [y], [z]) with the given
     * [width] / [height] / [facing]. Approximate (block-center precision, no surface offset): good
     * enough for placing acoustic emitters, not for rendering.
     */
    fun worldPose(
        x: Int, y: Int, z: Int, width: Int, height: Int, facing: DisplayFacing, depth: Int = 1,
    ): ScreenPose =
        withBounds(x, y, z, width, height, facing, depth) { maxX, maxY, maxZ ->
            val cx = (x + maxX + 1) / 2.0
            val cy = (y + maxY + 1) / 2.0
            val cz = (z + maxZ + 1) / 2.0
            val (nx, ny, nz) = when (facing) {
                DisplayFacing.NORTH -> Triple(0.0, 0.0, -1.0)
                DisplayFacing.SOUTH -> Triple(0.0, 0.0, 1.0)
                DisplayFacing.EAST -> Triple(1.0, 0.0, 0.0)
                DisplayFacing.WEST -> Triple(-1.0, 0.0, 0.0)
                DisplayFacing.UP -> Triple(0.0, 1.0, 0.0)
                DisplayFacing.DOWN -> Triple(0.0, -1.0, 0.0)
            }
            val (ux, uy, uz) = when (facing) {
                DisplayFacing.NORTH -> Triple(-1.0, 0.0, 0.0)
                DisplayFacing.SOUTH -> Triple(1.0, 0.0, 0.0)
                DisplayFacing.EAST -> Triple(0.0, 0.0, -1.0)
                DisplayFacing.WEST -> Triple(0.0, 0.0, 1.0)
                DisplayFacing.UP, DisplayFacing.DOWN -> Triple(1.0, 0.0, 0.0)
            }
            val (vx, vy, vz) = when (facing) {
                DisplayFacing.UP, DisplayFacing.DOWN -> Triple(0.0, 0.0, 1.0)
                else -> Triple(0.0, 1.0, 0.0)
            }
            ScreenPose(cx, cy, cz, nx, ny, nz, ux, uy, uz, vx, vy, vz)
        }

    /**
     * Places a display that rides a moving structure: translates the stack to the ship-transformed
     * anchor corner (relative to the camera) and then applies the structure's rotation and scale, so
     * every later local offset — surface clearance, facing correction, the `width` x `height` scale —
     * is expressed in the structure's own frame.
     *
     * The order matters and mirrors the affine layout: `world = T * R * S * local`, so the
     * translation goes on first, then the rotation, then the scale. Applying the rotation before the
     * translation would spin the display around the camera instead of around the anchor.
     *
     * Returns `false` when the matrix has no `T * R * S` decomposition (shear, a collapsed or
     * non-finite basis) and the caller must fall back to the untransformed placement. Never throws:
     * a physics blow-up must leave the display where its structure coordinates put it, not blank
     * every display in the world.
     */
    fun applyShipPlacement(
        stack: PoseStack,
        transform: AffineTransform,
        x: Int, y: Int, z: Int,
        cameraX: Double, cameraY: Double, cameraZ: Double,
    ): Boolean {
        val parts = AffineDecomposition.of(transform) ?: return false
        // Transform the anchor corner itself rather than pre-multiplying a translation: the rotation
        // pivot must be the structure origin, which is what `transformPoint` uses.
        val world = transform.transformPoint(x.toDouble(), y.toDouble(), z.toDouble())
        stack.translate(world[0] - cameraX, world[1] - cameraY, world[2] - cameraZ)
        val rotation = Quaternionf(
            parts.quaternionX.toFloat(),
            parts.quaternionY.toFloat(),
            parts.quaternionZ.toFloat(),
            parts.quaternionW.toFloat(),
        )
        //? if >=26.3 {
        stack.rotate(rotation)
        //?} else
        /*stack.mulPose(rotation)*/
        stack.scale(parts.scaleX.toFloat(), parts.scaleY.toFloat(), parts.scaleZ.toFloat())
        return true
    }

    /**
     * Distance the quad floats in front of the supporting blocks, in local block space. This is a secondary safety margin
     * on top of the depth-bias trick. Generous enough to clear the block face even on AMD/OpenGL where the
     * pipeline's GPU polygon-offset bias can silently fail (only the world-space lift remains effective).
     */
    private const val SURFACE_OFFSET = 0.05f

    /**
     * Larger surface offset used while a shader pack is active. Shader packs (notably `OptiFine` / `SEUS Renewed`) draw with
     * a different depth pass that needs more clearance to avoid z-fighting.
     */
    private const val SHADER_SURFACE_OFFSET = 0.08f

    /** Surface offset in effect right now: widened while a shader pack owns the depth buffer. */
    fun surfaceClearance(): Float =
        if (ShaderPackCompat.isShaderPackActive) SHADER_SURFACE_OFFSET else SURFACE_OFFSET

    /**
     * Applies the full transform for a screen of [width] x [height] blocks facing [facing]:
     * surface offset, per-facing corner correction, rotation, and scale. The stack is expected to
     * already be translated to the screen's anchor block.
     */
    fun applyScreenTransform(stack: PoseStack, facing: DisplayFacing, width: Int, height: Int) {
        moveForward(stack, facing, surfaceClearance())

        when (facing) {
            DisplayFacing.NORTH -> {
                moveHorizontal(stack, DisplayFacing.NORTH, -width.toFloat())
                moveForward(stack, DisplayFacing.NORTH, 1f)
            }

            DisplayFacing.SOUTH -> {
                moveHorizontal(stack, DisplayFacing.SOUTH, 1f)
                moveForward(stack, DisplayFacing.SOUTH, 1f)
            }

            DisplayFacing.EAST -> {
                moveHorizontal(stack, DisplayFacing.EAST, -(width - 1).toFloat())
                moveForward(stack, DisplayFacing.EAST, 2f)
            }

            DisplayFacing.WEST -> {}

            DisplayFacing.UP -> {
                stack.translate(0f, 1f, 0f)
                stack.translate(0f, 0f, height.toFloat())
            }

            DisplayFacing.DOWN -> {}
        }

        fixRotation(stack, facing)
        stack.scale(width.toFloat(), height.toFloat(), 0f)
    }

    /** Applies the quaternion rotation and position correction so the quad faces the correct direction for [facing]. */
    private fun fixRotation(stack: PoseStack, facing: DisplayFacing) {
        val rotation: Quaternionf = when (facing) {
            DisplayFacing.NORTH -> Quaternionf().rotationY(Math.toRadians(180.0).toFloat()).also {
                stack.translate(0f, 0f, 1f)
            }

            DisplayFacing.WEST -> Quaternionf().rotationY(Math.toRadians(-90.0).toFloat()).also {
                stack.translate(0f, 0f, 0f)
            }

            DisplayFacing.EAST -> Quaternionf().rotationY(Math.toRadians(90.0).toFloat()).also {
                stack.translate(-1f, 0f, 1f)
            }

            DisplayFacing.SOUTH -> Quaternionf().also { stack.translate(-1f, 0f, 0f) }

            DisplayFacing.UP -> Quaternionf().rotationX(Math.toRadians(-90.0).toFloat())

            DisplayFacing.DOWN -> Quaternionf().rotationX(Math.toRadians(90.0).toFloat())
        }
        //? if >=26.3 {
        stack.rotate(rotation)
        //?} else
        /*stack.mulPose(rotation)*/
    }

    /**
     * Nudges [stack] [amount] blocks toward the viewer along [facing]'s outward normal. Call this before [applyScale],
     * so the lift isn't itself scaled.
     */
    fun liftTowardViewer(stack: PoseStack, facing: DisplayFacing, amount: Float) = moveForward(stack, facing, amount)

    /** Translates [stack] by [amount] blocks in the forward axis of [facing]. */
    private fun moveForward(stack: PoseStack, facing: DisplayFacing, amount: Float) {
        when (facing) {
            DisplayFacing.NORTH -> stack.translate(0f, 0f, -amount)
            DisplayFacing.WEST -> stack.translate(-amount, 0f, 0f)
            DisplayFacing.EAST -> stack.translate(amount, 0f, 0f)
            DisplayFacing.SOUTH -> stack.translate(0f, 0f, amount)
            DisplayFacing.UP -> stack.translate(0f, amount, 0f)
            DisplayFacing.DOWN -> stack.translate(0f, -amount, 0f)
        }
    }

    /** Translates [stack] by [amount] blocks along the horizontal axis perpendicular to [facing]. */
    private fun moveHorizontal(stack: PoseStack, facing: DisplayFacing, amount: Float) {
        when (facing) {
            DisplayFacing.NORTH -> stack.translate(-amount, 0f, 0f)
            DisplayFacing.WEST -> stack.translate(0f, 0f, amount)
            DisplayFacing.EAST -> stack.translate(0f, 0f, -amount)
            DisplayFacing.SOUTH -> stack.translate(amount, 0f, 0f)
            DisplayFacing.UP, DisplayFacing.DOWN -> {}
        }
    }
}

/** World-space center + orthonormal (normal, uAxis, vAxis) basis for a screen, see [DisplayGeometry.worldPose]. */
internal data class ScreenPose(
    val centerX: Double, val centerY: Double, val centerZ: Double,
    val normalX: Double, val normalY: Double, val normalZ: Double,
    val uAxisX: Double, val uAxisY: Double, val uAxisZ: Double,
    val vAxisX: Double, val vAxisY: Double, val vAxisZ: Double,
)
