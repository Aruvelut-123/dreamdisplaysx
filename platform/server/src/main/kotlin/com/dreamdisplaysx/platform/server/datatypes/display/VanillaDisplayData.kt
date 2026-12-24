package com.dreamdisplaysx.platform.server.datatypes.display

import com.dreamdisplaysx.api.display.model.property.DisplayRotation
import com.dreamdisplaysx.platform.server.utils.RegionUtil
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.phys.AABB
import java.util.*

/**
 * Vanilla implementation of [DisplayData], shared by `Fabric` and `NeoForge`.
 */
class VanillaDisplayData(
    /** Unique identifier for the display. */
    override val id: UUID,

    /** Unique identifier for the owner of the display. */
    override val ownerId: UUID,

    /** Unique identifier for the world the display is in. */
    val worldKey: String,

    /** One corner of the display area. */
    val pos1: BlockPos,

    /** Opposite corner of the display area. */
    val pos2: BlockPos,

    /** Width of the display in blocks. */
    override val width: Int,

    /** Height of the display in blocks. */
    override val height: Int,

    /** Direction the display is facing. Default is `NORTH`. */
    val facing: Direction,

    /** Content rotation; only meaningful for floor / ceiling (`UP` / `DOWN`) facings. */
    override val rotation: DisplayRotation = DisplayRotation.NONE,

    /** True for the synthetic display backing a URL-only fullscreen broadcast. */
    virtual: Boolean = false,

    /** True when the screen wraps slabs and stairs inside the box. */
    override val conforming: Boolean = false,

    /** Valkyrien Skies ship the block corners belong to, or `0` for a world-anchored display. */
    override var shipId: Long = 0L,
) : BaseDisplayData(virtual) {
    /** Bounding box of the display area. */
    private val region = RegionUtil.calculateRegion(pos1, pos2)

    /** Region. */
    val minX = region.minX
    val minY = region.minY
    val minZ = region.minZ
    val maxX = region.maxX
    val maxY = region.maxY
    val maxZ = region.maxZ

    /** Blocks the screen extends away from [facing]. Derived from the saved corners, so old rows stay one block deep. */
    override val depth: Int
        get() = when (facing) {
            Direction.NORTH, Direction.SOUTH -> maxZ - minZ + 1
            Direction.EAST, Direction.WEST -> maxX - minX + 1
            else -> maxY - minY + 1
        }.coerceAtLeast(1)

    /** Bounding box of the display area, calculated from the two corner positions. */
    val box: AABB = AABB(
        minX.toDouble(), minY.toDouble(), minZ.toDouble(),
        (maxX + 1).toDouble(), (maxY + 1).toDouble(), (maxZ + 1).toDouble(),
    )
}
