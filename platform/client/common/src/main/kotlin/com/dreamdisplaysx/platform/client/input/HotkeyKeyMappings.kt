package com.dreamdisplaysx.platform.client.input

import com.dreamdisplaysx.platform.client.utils.identifier
import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.KeyMapping

/**
 * Creates the vanilla `KeyMapping`s behind [DisplayHotkeys], so the mod's hotkeys show up in
 * `Options -> Controls` and players can rebind them.
 *
 * ## Version gates
 *
 * `KeyMapping`'s category argument changed type in 1.21.11:
 *
 * - 1.18.2 – 1.21.1: `KeyMapping(String, int, String)` / `(String, Type, int, String)` — a plain
 *   translation-key string such as `"key.categories.movement"`.
 * - 1.21.11+: `KeyMapping(String, int, KeyMapping.Category)` — a record wrapping an `Identifier`,
 *   registered through `KeyMapping.Category.register(Identifier)`. That call throws
 *   `IllegalArgumentException` on a duplicate id, hence the single lazy instance in [category].
 *
 * The category *translation key* differs too, and Minecraft derives it from the `Identifier`:
 * `Identifier.toLanguageKey("key.category")` yields `key.category.dreamdisplaysx.hotkeys`, i.e.
 * `<prefix>.<namespace>.<path>`. The lang files therefore carry both spellings — the legacy
 * `key.categories.dreamdisplaysx` for 1.18.2–1.21.1 and the namespaced one for 1.21.11+; a missing
 * one just shows the raw key on that version.
 *
 * `InputConstants.Type` also changed in 26.3: `KEYSYM` was renamed to `KEYBOARD` and `SCANCODE` was
 * removed. Checked against the official 26.1.2 / 26.2 / 26.3 client jars — 26.1.2 and 26.2 still
 * expose `KEYSYM`/`SCANCODE`/`MOUSE`, 26.3 exposes only `KEYBOARD`/`MOUSE`. Hence [keyboardType].
 *
 * Whatever a loader does, it must call [create] and then [attach]; that is what turns the binding
 * into something [DisplayHotkeyActions] can act on.
 */
object HotkeyKeyMappings {
    /**
     * The `KeyMapping` category object on 1.21.11+.
     *
     * Lazy and single-instance on purpose: `Category.register` rejects a second registration of the
     * same id, so a dev `runClient` relaunch reusing this JVM must not build a fresh one.
     */
    //? if >=1.21.11 {
    // NeoForge 1.21.11+ marks `Category.register` `@Deprecated` and points at
    // `RegisterKeyMappingsEvent.registerCategory`, but the patch only adds the annotation: the body
    // still appends to `SORT_ORDER`, so the call keeps working and the mapping still groups under our
    // category. Going through the event instead would force this common file to name a NeoForge type
    // and stop Fabric/Forge from sharing it, which is a worse trade than one suppressed warning.
    @Suppress("DEPRECATION")
    private val category by lazy { KeyMapping.Category.register(identifier("dreamdisplaysx", "hotkeys")) }
    //?}

    /**
     * The `InputConstants.Type` used for keyboard bindings on this Minecraft version.
     *
     * Split out so the 26.3 rename lives in exactly one place instead of at every construction site.
     */
    private val keyboardType: InputConstants.Type
        get() =
            //? if >=26.3 {
            InputConstants.Type.KEYBOARD
            //?} else
            /*InputConstants.Type.KEYSYM*/

    /**
     * The key code this Minecraft version treats as "Not bound".
     *
     * 26.3 moved keyboard input from GLFW to SDL: `InputConstants.Type.KEYSYM` became `KEYBOARD`,
     * keyboard values are SDL scancodes, and `InputConstants.UNKNOWN` is scancode `0` instead of
     * `-1`. `KeyMapping.shouldSetOnIngameFocus()` only skips the version's own `UNKNOWN`, and
     * `InputConstants.isKeyDown(int)` indexes `SDL_GetKeyboardState()` directly, so a `-1` keyboard
     * default reaches `isKeyDown(-1)` and throws `IndexOutOfBoundsException` out of
     * `KeyMapping.setAll()` — which `MouseHandler.grabMouse()` calls the moment a world finishes
     * loading. Below 26.3 `-1` is still the real `UNKNOWN` value and already works.
     */
    private val unboundKey: Int
        get() =
            //? if >=26.3 {
            InputConstants.UNKNOWN.getValue()
            //?} else
            /*DisplayHotkeys.UNBOUND_KEY*/

    /**
     * Creates one `KeyMapping` for every [DisplayHotkeys] entry, in catalog order.
     *
     * Every mapping starts unbound ([unboundKey]), which Minecraft renders as "Not bound": the
     * player is expected to assign the key in Controls, and vanilla persists it to `options.txt`
     * from there.
     *
     * @return the created mappings, in [DisplayHotkeys.ALL] order.
     */
    fun create(): List<KeyMapping> =
        DisplayHotkeys.ALL.map { binding ->
            val type = if (binding.isMouse) InputConstants.Type.MOUSE else keyboardType
            val defaultKey = DisplayHotkeys.resolvedDefaultKey(binding, unboundKey)
            //? if >=1.21.11 {
            KeyMapping(DisplayHotkeys.labelKey(binding), type, defaultKey, category)
            //?} else
            /*KeyMapping(DisplayHotkeys.labelKey(binding), type, defaultKey, DisplayHotkeys.LEGACY_CATEGORY_KEY)*/
        }

    /**
     * Wires [mappings] into [ModKeyMappings], so a press becomes an action.
     *
     * Ids are matched to [DisplayHotkeys.ALL] by position, which is why [create] returns them in
     * catalog order. Attaching replaces rather than appends, so calling this twice cannot make a
     * single press fire twice. The list is kept for [repairPersistedUnbound].
     */
    fun attach(mappings: List<KeyMapping>) {
        liveMappings = mappings
        mappings.zip(DisplayHotkeys.ALL).forEach { (mapping, binding) ->
            ModKeyMappings.attach(binding.id) { mapping.consumeClick() }
        }
    }

    /** The mappings created by [create] and wired up by [attach]; empty before a loader runs. */
    private var liveMappings: List<KeyMapping> = emptyList()

    /** Guards [repairPersistedUnbound] so it runs once per launch rather than every tick. */
    private var repairAttempted = false

    /**
     * Heals the four bindings on 26.3 if `options.txt` still carries `key.keyboard.-1`.
     *
     * Builds before the [unboundKey] fix registered the hotkeys with `-1` as their default, and
     * vanilla's `Options` writes *every* `KeyMapping` to `options.txt` — so that broken default was
     * persisted as `key_key.dreamdisplaysx.*:key.keyboard.-1`. `InputConstants.getKey` parses the
     * trailing number back into `Type.KEYBOARD.getOrCreate(-1)`, which `KeyMapping.shouldSetOnIngameFocus`
     * accepts and `InputConstants.isKeyDown` then indexes `SDL_GetKeyboardState()` with, crashing on
     * the next `KeyMapping.setAll()`. Fixing the default alone would leave every existing config
     * broken, so the first client tick rewrites any of our mappings still holding the legacy `-1`
     * to [InputConstants.UNKNOWN]; vanilla writes the corrected `key.keyboard.unknown` on the next
     * save. Must run before the first `MouseHandler.grabMouse()` (i.e. before a world is joined).
     *
     * @return how many bindings were repaired; always `0` below 26.3, where `-1` *is* `UNKNOWN`.
     */
    fun repairPersistedUnbound(): Int {
        //? if >=26.3 {
        if (repairAttempted) return 0
        repairAttempted = true
        val legacyUnbound = keyboardType.getOrCreate(DisplayHotkeys.UNBOUND_KEY)
        var repaired = 0
        for (mapping in liveMappings) {
            if (mapping.matches(legacyUnbound)) {
                mapping.setKey(InputConstants.UNKNOWN)
                repaired++
            }
        }
        return repaired
        //?} else
        /*return 0*/
    }
}
