package dev.tessella.input

/**
 * Edições puras de perfil usadas pelo editor e pela tela de ajustes. Cada uma
 * devolve um perfil novo; quem chama grava.
 */
object ProfileEdits {

    fun nextId(prefix: String, taken: Collection<String>): String {
        var n = 1
        while ("$prefix$n" in taken) n++
        return "$prefix$n"
    }

    fun ControlSetup.withBinding(binding: TouchBinding): ControlSetup {
        val i = bindings.indexOfFirst { it.id == binding.id }
        val fixed = binding.copy(target = binding.target.sanitized())
        return copy(bindings = if (i < 0) bindings + fixed else bindings.toMutableList().also { it[i] = fixed })
    }

    fun ControlSetup.withoutBinding(id: String): ControlSetup =
        copy(bindings = bindings.filterNot { it.id == id })

    fun ControlSetup.newBinding(source: BindingSource, target: TouchTarget): Pair<ControlSetup, TouchBinding> {
        val b = TouchBinding(nextId("b", bindings.map { it.id }), source, target.sanitized())
        return copy(bindings = bindings + b) to b
    }

    fun ControlSetup.withElement(element: OverlayElement): ControlSetup {
        val list = overlay.elements
        val i = list.indexOfFirst { it.id == element.id }
        val fixed = element.sanitized()
        val next = if (i < 0) list + fixed else list.toMutableList().also { it[i] = fixed }
        return copy(overlay = overlay.copy(elements = next))
    }

    fun ControlSetup.withoutElement(id: String): ControlSetup =
        copy(overlay = overlay.copy(elements = overlay.elements.filterNot { it.id == id }))

    fun ControlSetup.newElement(kind: OverlayKind, x: Float, y: Float, label: String, emit: OverlayEmit): Pair<ControlSetup, OverlayElement> {
        val e = OverlayElement(nextId("o", overlay.elements.map { it.id }), kind, x, y, label = label, emit = emit).sanitized()
        return withElement(e) to e
    }

    fun ControlSetup.withRemap(from: Int, to: Int?): ControlSetup =
        copy(remap = if (to == null || to == from) remap - from else remap + (from to to))

    fun ControlSetup.withAxis(source: AxisSource, settings: AxisSettings): ControlSetup =
        copy(axes = axes + (source to settings.sanitized()))

    /** Salva a configuração ativa como preset (substitui um de mesmo nome). */
    fun ControlProfile.savePreset(name: String): ControlProfile {
        val clean = name.trim().take(ProfileJson.PRESET_NAME_MAX)
        if (clean.isEmpty()) return this
        val others = presets.filterNot { it.name == clean }
        return copy(presets = others + Preset(clean, setup))
    }

    fun ControlProfile.loadPreset(name: String): ControlProfile {
        val p = presets.firstOrNull { it.name == name } ?: return this
        return copy(setup = p.setup)
    }

    fun ControlProfile.deletePreset(name: String): ControlProfile =
        copy(presets = presets.filterNot { it.name == name })

    /** Volta a configuração ativa ao padrão; os presets ficam. */
    fun ControlProfile.resetSetup(): ControlProfile = copy(setup = ControlSetup())
}
