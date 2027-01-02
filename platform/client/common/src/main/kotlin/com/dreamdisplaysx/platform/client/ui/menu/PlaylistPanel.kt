package com.dreamdisplaysx.platform.client.ui.menu

import com.dreamdisplaysx.platform.client.ui.editBoxHasFocus
import com.dreamdisplaysx.platform.client.ui.editBoxSetFocused
import com.dreamdisplaysx.platform.client.utils.translatableText
import com.dreamdisplaysx.api.playback.model.PlaylistCommandAction
import com.dreamdisplaysx.api.playback.model.PlaylistEndBehavior
import com.dreamdisplaysx.api.playback.model.PlaylistEnqueuePolicy
import com.dreamdisplaysx.core.protocol.common.packets.PlaylistItem
import com.dreamdisplaysx.platform.client.managers.PlaylistStateStore
import com.dreamdisplaysx.platform.client.ui.GuiGraphicsCompat
import com.dreamdisplaysx.platform.client.ui.drawText
//? if <1.21.11 {
import com.dreamdisplaysx.platform.client.ui.enableScissorPoseAware
//?}
import com.dreamdisplaysx.platform.client.ui.kit.UiRect
import com.dreamdisplaysx.platform.client.ui.kit.UiTheme
import com.dreamdisplaysx.platform.client.ui.kit.UiWidget
import com.dreamdisplaysx.platform.client.ui.widgets.IconButton
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.components.EditBox
import net.minecraft.network.chat.Component
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The playlist panel shown in the menu's "Playlist" tab. Renders the server-authoritative queue
 * ([PlaylistStateStore]), lets the player add a URL, reorder / remove / skip items, and the owner
 * change the two queue policies plus the end-of-queue behavior. Every mutation is a
 * [PlaylistCommand] to the server; the echo snapshot re-renders this panel.
 */
class PlaylistPanel(
    private val displayId: UUID,
    private val isOwnerOrAdmin: () -> Boolean,
) : UiWidget(translatableText("dreamdisplaysx.ui.playlist")) {

    private val font = Minecraft.getInstance().font
    private val urlBox = EditBox(font, 0, 0, 100, 18, translatableText("dreamdisplaysx.ui.playlist_add_hint"))
    private val titleBox = EditBox(font, 0, 0, 100, 18, translatableText("dreamdisplaysx.ui.playlist_title_hint"))
    private val addButton = IconButton("search") { submit() }
    private val nextButton = IconButton("right") {
        PlaylistStateStore.send(displayId, PlaylistCommandAction.NEXT.wire)
    }
    private val clearButton = IconButton("delete") {
        PlaylistStateStore.send(displayId, PlaylistCommandAction.CLEAR.wire)
    }
    private val policyButton = IconButton("lock") { togglePolicy() }
    private val endBehaviorButton = IconButton("pause") { toggleEndBehavior() }
    private val modeButton = IconButton(
        icon = { IconButton.modIcon(if (modeEnabled()) "play" else "pause") },
    ) { toggleMode() }

    /** Scroll offset in pixels over the queue rows. */
    private var scroll = 0

    init {
        urlBox.setMaxLength(512)
        titleBox.setMaxLength(64)
    }

    /** Children that must receive vanilla input / render passes (URL box, buttons). */
    val children: List<net.minecraft.client.gui.components.AbstractWidget>
        get() = listOf(urlBox, titleBox, addButton, nextButton, clearButton, policyButton, endBehaviorButton, modeButton)

    private fun state() = PlaylistStateStore.stateOf(displayId)

    /** Whether playlist mode is on (defaults to on while no snapshot has arrived yet). */
    private fun modeEnabled(): Boolean = state()?.enabled != false

    private fun toggleMode() {
        PlaylistStateStore.send(displayId, PlaylistCommandAction.SET_ENABLED.wire, enabled = !modeEnabled())
    }

    private fun togglePolicy() {
        val s = state() ?: return
        val next = when (PlaylistEnqueuePolicy.fromWire(s.enqueuePolicy)) {
            PlaylistEnqueuePolicy.EVERYONE -> PlaylistEnqueuePolicy.OWNER_APPROVAL
            PlaylistEnqueuePolicy.OWNER_APPROVAL -> PlaylistEnqueuePolicy.OWNER_ONLY
            else -> PlaylistEnqueuePolicy.EVERYONE
        }
        PlaylistStateStore.send(displayId, PlaylistCommandAction.SET_ENQUEUE_POLICY.wire, enqueuePolicy = next.wire)
    }

    private fun toggleEndBehavior() {
        val s = state() ?: return
        val next = when (PlaylistEndBehavior.fromWire(s.endBehavior)) {
            PlaylistEndBehavior.PAUSE -> PlaylistEndBehavior.CONTINUE
            PlaylistEndBehavior.CONTINUE -> PlaylistEndBehavior.LOOP_CURRENT
            else -> PlaylistEndBehavior.PAUSE
        }
        PlaylistStateStore.send(displayId, PlaylistCommandAction.SET_END_BEHAVIOR.wire, endBehavior = next.wire)
    }

    /** Adds [urlBox]'s content to the queue; the title box content is used as its display title. */
    private fun submit() {
        val url = urlBox.value.trim()
        if (url.isEmpty()) return
        PlaylistStateStore.send(
            displayId,
            PlaylistCommandAction.ADD.wire,
            url = url,
            title = titleBox.value.trim(),
        )
        urlBox.value = ""
        titleBox.value = ""
    }

    /** Plays the item at [index] immediately (owner / admin only, enforced server-side). */
    private fun skipTo(item: PlaylistItem) {
        PlaylistStateStore.send(displayId, PlaylistCommandAction.SKIP_TO.wire, itemId = item.itemId)
    }

    private fun remove(item: PlaylistItem) {
        PlaylistStateStore.send(displayId, PlaylistCommandAction.REMOVE.wire, itemId = item.itemId)
    }

    private fun approve(item: PlaylistItem) {
        PlaylistStateStore.send(displayId, PlaylistCommandAction.APPROVE.wire, itemId = item.itemId)
    }

    private fun reject(item: PlaylistItem) {
        // Owners reject pending requests; requesters cancel their own pending rows. The server
        // intentionally exposes cancellation as REMOVE, not REJECT, to keep approval semantics owner-only.
        val action = if (isOwnerOrAdmin()) PlaylistCommandAction.REJECT else PlaylistCommandAction.REMOVE
        PlaylistStateStore.send(displayId, action.wire, itemId = item.itemId)
    }

    private fun move(item: PlaylistItem, to: Int) {
        PlaylistStateStore.send(displayId, PlaylistCommandAction.MOVE.wire, itemId = item.itemId, position = to)
    }

    /** Places this panel into [panel] and draws it. Version-neutral, mirroring [SettingsSection.render]. */
    fun render(g: GuiGraphicsCompat, panel: UiRect, mouseX: Int, mouseY: Int) {
        place(panel)
        draw(g, mouseX, mouseY, 0f)
    }

    override fun draw(g: GuiGraphicsCompat, mouseX: Int, mouseY: Int, partialTick: Float) {
        // Vanilla child widgets are drawn through the screen's child list (DisplayMenu adds them);
        // this method paints the panel's own chrome: rows, labels, scrollbar.
        val s = state()

        val innerX = x + UiTheme.PANEL_PADDING_X
        val innerW = width - UiTheme.PANEL_PADDING_X * 2

        // Top bar: mode / next / clear / policy / end-behavior buttons on the right, labels on the left.
        val topY = y + 4
        val btnH = 16
        val btnGap = 2
        endBehaviorButton.place(UiRect(x + width - UiTheme.PANEL_PADDING_X - btnH, topY, btnH, btnH))
        policyButton.place(UiRect(x + width - UiTheme.PANEL_PADDING_X - (btnH + btnGap) * 2, topY, btnH, btnH))
        clearButton.place(UiRect(x + width - UiTheme.PANEL_PADDING_X - (btnH + btnGap) * 3, topY, btnH, btnH))
        nextButton.place(UiRect(x + width - UiTheme.PANEL_PADDING_X - (btnH + btnGap) * 4, topY, btnH, btnH))
        modeButton.place(UiRect(x + width - UiTheme.PANEL_PADDING_X - (btnH + btnGap) * 5, topY, btnH, btnH))

        // Playlist mode state always shows (even before the first snapshot arrives), so the owner can
        // flip it without waiting for a queue echo.
        val modeOn = modeEnabled()
        g.drawText(
            font,
            translatableText(
                if (modeOn) "dreamdisplaysx.ui.playlist_mode_on" else "dreamdisplaysx.ui.playlist_mode_off",
            ).string,
            innerX, topY - 2, if (modeOn) 0xFF7BD389.toInt() else UiTheme.TEXT_DIM, false,
        )

        // Add row: URL box + optional title box + add button, right under the top bar. Placed before
        // the state check so the input row stays put even while the first snapshot is still in flight.
        val addY = topY + btnH + font.lineHeight * 2 + 6
        val boxH = 16
        urlBox.x = innerX
        urlBox.y = addY
        urlBox.width = innerW - (boxH + 2) - 90
        titleBox.x = urlBox.x + urlBox.width + 2
        titleBox.y = addY
        titleBox.width = 88
        addButton.place(UiRect(titleBox.x + titleBox.width + 2, addY, boxH, boxH))

        if (s == null) {
            g.drawText(
                font, translatableText("dreamdisplaysx.ui.playlist_empty").string,
                innerX, addY + boxH + 8, UiTheme.TEXT_DIM, false,
            )
            return
        }

        val policy = PlaylistEnqueuePolicy.fromWire(s.enqueuePolicy)
        val policyText = translatableText(
            when (policy) {
                PlaylistEnqueuePolicy.EVERYONE -> "dreamdisplaysx.ui.playlist_policy_everyone"
                PlaylistEnqueuePolicy.OWNER_APPROVAL -> "dreamdisplaysx.ui.playlist_policy_approval"
                else -> "dreamdisplaysx.ui.playlist_policy_owner"
            },
        )
        val endBehavior = PlaylistEndBehavior.fromWire(s.endBehavior)
        val endText = translatableText(
            when (endBehavior) {
                PlaylistEndBehavior.PAUSE -> "dreamdisplaysx.ui.playlist_end_pause"
                PlaylistEndBehavior.CONTINUE -> "dreamdisplaysx.ui.playlist_end_continue"
                else -> "dreamdisplaysx.ui.playlist_end_loop"
            },
        )
        // Two stacked mini-labels on the left under the mode line: policy (top) and end behavior (bottom).
        g.drawText(font, policyText.string, innerX, topY + font.lineHeight - 2, UiTheme.TEXT_DIM, false)
        g.drawText(font, endText.string, innerX, topY + font.lineHeight * 2 - 2, UiTheme.TEXT_DIM, false)

        // Queue rows.
        val rowsTop = rowsTopY()
        val rowH = 18
        val rowCount = s.items.size
        val visibleRows = max(0, (y + height - UiTheme.PANEL_PADDING_Y - rowsTop) / rowH)
        val maxScroll = max(0, rowCount - visibleRows)
        scroll = scroll.coerceIn(0, maxScroll)
        val playing = s.currentIndex

        for (vi in 0 until visibleRows) {
            val index = vi + scroll
            if (index >= rowCount) break
            val item = s.items[index]
            val rowY = rowsTop + vi * rowH
            val rowRect = UiRect(innerX, rowY, innerW, rowH - 2)

            val isPlaying = index == playing
            val bgColor = when {
                isPlaying -> UiTheme.ACTIVE_ROW_FILL
                item.pending -> 0x30A0A000.toInt()
                rowRect.contains(mouseX, mouseY) -> UiTheme.HOVER_FILL
                else -> 0
            }
            if (bgColor != 0) g.fill(rowRect.x, rowRect.y, rowRect.right, rowRect.bottom, bgColor)

            val label = when {
                isPlaying -> "▶ "
                item.pending -> "⏳ "
                else -> ""
            } + (item.title.ifBlank { item.url }).take(60)

            // Requester tag: show the player name resolved by the server; older servers may not
            // send one, in which case fall back to the short UUID. It reserves room for the three
            // row action glyphs (▲ ▼ ✕) so neither the title nor the tag can overlap the other.
            val byText = translatableText("dreamdisplaysx.ui.playlist_by").string
            val requester = item.requesterName.ifBlank { item.requesterId.toString().take(8) }
            val tagW = font.width(byText + requester)
            val tagX = rowRect.right - tagW - 74
            g.drawText(
                font, byText + requester,
                tagX, rowRect.y + 4, UiTheme.TEXT_DIM, false,
            )

            // Title: clipped to the space left of the requester tag; a hovered overflowing title
            // scrolls instead of spilling over the tag.
            val titleX = rowRect.x + 2
            val availW = tagX - 4 - titleX
            val hovered = rowRect.contains(mouseX, mouseY)
            drawRowTitle(
                g, label, titleX, rowRect.y + 4,
                if (item.pending) UiTheme.TEXT_DIM else UiTheme.TEXT_PRIMARY,
                availW, hovered, item.itemId,
            )

            // Per-row actions: approve / reject for pending rows (owner), move up / down + remove
            // for the rest. Left-to-right order: ▲ ▼ ✕ (remove stays rightmost as before).
            val canAct = isOwnerOrAdmin() || item.requesterId == clientPlayerId()
            if (canAct && hovered) {
                val ax = rowRect.right - 16
                if (item.pending) {
                    // Approve on the left of reject.
                    g.drawText(font, "✓", ax - 14, rowRect.y + 4, 0xFF55FF55.toInt(), false)
                    g.drawText(font, "✕", ax, rowRect.y + 4, 0xFFFF5555.toInt(), false)
                } else {
                    if (index > 0) g.drawText(font, "▲", ax - 28, rowRect.y + 4, UiTheme.TEXT_DIM, false)
                    if (index < s.items.size - 1) g.drawText(font, "▼", ax - 14, rowRect.y + 4, UiTheme.TEXT_DIM, false)
                    g.drawText(font, "✕", ax, rowRect.y + 4, 0xFFFF5555.toInt(), false)
                }
            }
        }

        // Pending rows also render drag arrows for the owner (simple move up / down).
        drawScrollbar(g, innerX + innerW + 2, rowsTop, (visibleRows * rowH).coerceAtMost(height), rowCount, maxScroll)

        // Keep vanilla children visible only when this panel is on screen.
        val visible = width > 0 && height > 0
        urlBox.visible = visible
        titleBox.visible = visible
        addButton.visible = visible
        nextButton.visible = visible
        clearButton.visible = visible
        policyButton.visible = visible
        endBehaviorButton.visible = visible
    }

    /**
     * Title-marquee state: the item being hovered and how long it has been hovered. After a short
     * dwell the title starts scrolling right-to-left so long entries become readable without ever
     * overlapping the requester tag (the clip below guarantees that).
     */
    private var marqueeItem: UUID? = null
    private var marqueeSinceMs = 0L

    private companion object {
        /** Dwell time before a hovered overflowing title starts scrolling. */
        private val MARQUEE_DWELL_MS = 600L

        /** Total rightward traversal duration of the marquee, derived from the text width. */
        private const val MARQUEE_SPEED_PX_PER_S = 30f
    }

    /**
     * Draws a queue-row title clipped to [maxW]. Static while it fits; once hovered longer than
     * the dwell it scrolls right-to-left and back so the full text is readable in place.
     */
    private fun drawRowTitle(
        g: GuiGraphicsCompat,
        label: String,
        x: Int,
        y: Int,
        color: Int,
        maxW: Int,
        hovered: Boolean,
        itemId: UUID,
    ) {
        val textW = font.width(label)
        if (textW <= maxW) {
            g.drawText(font, label, x, y, color, false)
            return
        }
        // Overflowing: clip, then marquee on hover after the dwell.
        //? if >=1.21.11 {
        g.enableScissor(x, y - 2, x + maxW, y + font.lineHeight + 2)
        //?} else
        /*g.enableScissorPoseAware(x, y - 2, x + maxW, y + font.lineHeight + 2)*/
        val now = System.currentTimeMillis()
        if (hovered) {
            if (marqueeItem != itemId) {
                marqueeItem = itemId
                marqueeSinceMs = now
            }
            val hoverMs = now - marqueeSinceMs
            if (hoverMs >= MARQUEE_DWELL_MS) {
                val travel = textW - maxW
                val cycleMs = (travel / MARQUEE_SPEED_PX_PER_S * 1000f).toLong().coerceAtLeast(400L) * 2
                val phase = ((hoverMs - MARQUEE_DWELL_MS) % cycleMs).toFloat() / cycleMs
                // 0..1..0 triangle wave: scroll left then glide back.
                val offset = (if (phase < 0.5f) phase * 2f else 2f - phase * 2f) * travel
                g.drawText(font, label, x - offset.roundToInt(), y, color, false)
            } else {
                g.drawText(font, label, x, y, color, false)
            }
        } else {
            if (marqueeItem == itemId) marqueeItem = null
            g.drawText(font, label, x, y, color, false)
        }
        g.disableScissor()
    }

    private fun clientPlayerId(): UUID =
        Minecraft.getInstance().player?.uuid ?: UUID(0L, 0L)

    /** Simple track-only scrollbar. */
    private fun drawScrollbar(g: GuiGraphicsCompat, barX: Int, top: Int, viewH: Int, count: Int, maxScroll: Int) {
        if (maxScroll <= 0) return
        g.fill(barX, top, barX + 3, top + viewH, UiTheme.SCROLLBAR_TRACK)
        val len = max(14, (viewH.toFloat() * viewH / (count * 18)).toInt())
        val start = top + (scroll.toFloat() / maxScroll * (viewH - len)).toInt()
        g.fill(barX, start, barX + 3, start + len, UiTheme.SCROLLBAR_THUMB)
    }

    /** Click handling in virtual coordinates; returns true when consumed. */
    fun handleClick(mx: Int, my: Int): Boolean {
        val s = state() ?: return false
        // Per-row action buttons (same header geometry as [draw]).
        val rowsTop = rowsTopY()
        val rowH = 18
        val idx = (my - rowsTop) / rowH + scroll
        if (idx in s.items.indices) {
            val item = s.items[idx]
            val innerX = x + UiTheme.PANEL_PADDING_X
            val innerW = width - UiTheme.PANEL_PADDING_X * 2
            val rowRect = UiRect(innerX, rowsTop + (idx - scroll) * rowH, innerW, rowH - 2)
            if (rowRect.contains(mx, my)) {
                val ax = rowRect.right - 16
                if (item.pending && mx >= ax - 14 && mx <= ax - 4) {
                    if (isOwnerOrAdmin()) approve(item) else return false
                    return true
                }
                if (item.pending && mx >= ax && mx <= ax + 10) {
                    if (isOwnerOrAdmin() || item.requesterId == clientPlayerId()) reject(item)
                    return true
                }
                if (!item.pending) {
                    // ▲ (ax-28..ax-18) and ▼ (ax-14..ax-4) sit left of the ✕ glyph (ax..ax+10).
                    if (isOwnerOrAdmin() && mx >= ax - 28 && mx <= ax - 18 && idx > 0) {
                        move(item, idx - 1)
                        return true
                    }
                    if (isOwnerOrAdmin() && mx >= ax - 14 && mx <= ax - 4 && idx < s.items.size - 1) {
                        move(item, idx + 1)
                        return true
                    }
                    if (mx >= ax && mx <= ax + 10) {
                        if (isOwnerOrAdmin() || item.requesterId == clientPlayerId()) remove(item)
                        return true
                    }
                }
                // Plain click elsewhere on the row: owner / admin skips to it.
                if (isOwnerOrAdmin()) {
                    skipTo(item)
                    return true
                }
            }
        }
        return false
    }

    /** Mouse-wheel scroll; returns true when consumed. */
    fun handleScroll(mouseY: Int, scrollY: Double): Boolean {
        val rowsTop = rowsTopY()
        if (mouseY < rowsTop || mouseY > y + height) return false
        scroll = (scroll - scrollY.toInt()).coerceAtLeast(0)
        return true
    }

    /** Top of the queue rows, matching the header geometry in [draw]. */
    private fun rowsTopY(): Int {
        val topY = y + 4
        val btnH = 16
        val addY = topY + btnH + font.lineHeight * 2 + 6
        return addY + 16 + 6
    }

    /** Focuses the URL box when the tab opens. */
    fun focusInput() {
        editBoxSetFocused(urlBox, true)
        urlBox.setValue("")
    }

    /** True when either text box currently holds keyboard focus. */
    fun isTyping(): Boolean = editBoxHasFocus(urlBox) || editBoxHasFocus(titleBox)
}
