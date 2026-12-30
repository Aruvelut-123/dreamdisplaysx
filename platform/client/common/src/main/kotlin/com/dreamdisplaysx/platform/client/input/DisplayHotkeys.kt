package com.dreamdisplaysx.platform.client.input

/**
 * Every hotkey the mod exposes in Minecraft's own `Options -> Controls` menu.
 *
 * A hotkey only becomes editable there if it is listed here *and* a loader turns it into a real
 * `KeyMapping`. Adding an entry to [ALL] therefore means "players can rebind this"; touching only
 * [KeyBindingRegistry] would leave it invisible, which is exactly the gap this catalog closes.
 *
 * ## Why the defaults are unbound
 *
 * [UNBOUND_KEY] (`-1` on 1.18.2–26.2, the `InputConstants.UNKNOWN` value those versions use) is the
 * catalog's "Not bound" sentinel, resolved per version by [resolvedDefaultKey]. Shipping a guessed
 * default would shadow a
 * name a player already uses — and vanilla shows such a clash as a red conflict, with both actions
 * still firing. Since the whole point of the Controls integration is letting the player choose, the
 * catalog refuses to pick for them: assign any key once in Controls and it persists in `options.txt`
 * like a vanilla binding. The legacy right-click + sneak path to the menu is untouched and needs no
 * binding at all, so a fresh install loses no functionality.
 *
 * ## What intentionally stays out
 *
 * The in-menu keys are not here: `Space` (play/pause), arrows (seek / volume), `M` (mute), digits
 * (jump to a percentage), `F` (fullscreen) and `P` (pop-out) are handled by `DisplayMenu.keyPressed`
 * and only exist while the menu is open. Vanilla's own bindings already own those key codes
 * worldwide — making `Space` a mod binding would make one press both jump and pause, and `M` / `F` /
 * the digits would collide with chat, offhand swap and the hotbar. A modal screen key is contextual
 * by nature and must not be a global binding.
 */
object DisplayHotkeys {
    /** Translation-key prefix for the legacy (`1.18.2`–`1.21.1`) category argument. */
    const val LEGACY_CATEGORY_KEY: String = "key.categories.dreamdisplaysx"

    /** Translation key the `1.21.11+` `KeyMapping.Category` resolves to, derived from its id. */
    const val NAMESPACED_CATEGORY_KEY: String = "key.category.dreamdisplaysx.hotkeys"

    /**
     * The catalog's "Not bound" sentinel.
     *
     * This is what every default in [ALL] carries, and it is the GLFW-era `InputConstants.UNKNOWN`
     * value that 1.18.2–26.2 still use. It is **not** a valid key code on every version: 26.3 moved
     * keyboard input to SDL, where `InputConstants.UNKNOWN` is scancode `0`. A loader must therefore
     * pass [resolvedDefaultKey] (with the version's own `UNKNOWN` value) to the `KeyMapping`
     * constructor instead of handing this constant over — see [resolvedDefaultKey].
     */
    const val UNBOUND_KEY: Int = -1

    /**
     * Translates a catalog [KeyBinding.defaultKey] into the key code a vanilla `KeyMapping` must be
     * constructed with on this Minecraft version.
     *
     * Only the [UNBOUND_KEY] sentinel is rewritten; a real default key is passed through untouched.
     * On 26.3 `KeyMapping.shouldSetOnIngameFocus()` skips only `InputConstants.UNKNOWN` (scancode
     * `0`) and `InputConstants.isKeyDown(int)` reads `SDL_GetKeyboardState().get(key)` without a
     * bounds check, so an unresolved `-1` reaches `isKeyDown(-1)` and throws
     * `IndexOutOfBoundsException` from `KeyMapping.setAll()` on every `MouseHandler.grabMouse()`
     * (first tick after a world loads, closing any screen).
     *
     * @param unboundCode the current version's `InputConstants.UNKNOWN.getValue()`.
     */
    fun resolvedDefaultKey(binding: KeyBinding, unboundCode: Int): Int =
        if (binding.defaultKey == UNBOUND_KEY) unboundCode else binding.defaultKey

    /** Opens the display menu for the display under the crosshair. */
    const val OPEN_MENU_ID: String = "dreamdisplaysx.open_menu"

    /** Play/pause on the display under the crosshair. */
    const val TOGGLE_PLAYBACK_ID: String = "dreamdisplaysx.toggle_playback"

    /** Turns displays (and their audio) on or off client-side. */
    const val TOGGLE_DISPLAYS_ID: String = "dreamdisplaysx.toggle_displays"

    /** Opens the display under the crosshair fullscreen. */
    const val FULLSCREEN_ID: String = "dreamdisplaysx.fullscreen"

    /**
     * Every binding registered in Controls, in display order.
     *
     * Order is stable and is what [HotkeyKeyMappings.attach] relies on to match a created
     * `KeyMapping` back to its id.
     */
    val ALL: List<KeyBinding> = listOf(
        KeyBinding(
            id = OPEN_MENU_ID,
            defaultKey = UNBOUND_KEY,
            category = LEGACY_CATEGORY_KEY,
            description = "Open the display menu",
        ),
        KeyBinding(
            id = TOGGLE_PLAYBACK_ID,
            defaultKey = UNBOUND_KEY,
            category = LEGACY_CATEGORY_KEY,
            description = "Play / pause the targeted display",
        ),
        KeyBinding(
            id = TOGGLE_DISPLAYS_ID,
            defaultKey = UNBOUND_KEY,
            category = LEGACY_CATEGORY_KEY,
            description = "Enable / disable displays",
        ),
        KeyBinding(
            id = FULLSCREEN_ID,
            defaultKey = UNBOUND_KEY,
            category = LEGACY_CATEGORY_KEY,
            description = "Open the targeted display fullscreen",
        ),
    )

    /** Translation key for [binding]'s Controls label, e.g. `key.dreamdisplaysx.toggle_playback`. */
    fun labelKey(binding: KeyBinding): String = "key.${binding.id}"

    /** Returns the catalog entry with [id], or `null`. */
    fun findById(id: String): KeyBinding? = ALL.firstOrNull { it.id == id }
}