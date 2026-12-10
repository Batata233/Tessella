package dev.tessella.input

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sign

/** Vetor 2D simples (analógico: x para a direita, y para baixo, como o Android). */
data class Vec2(val x: Float, val y: Float) {
    val length: Float get() = hypot(x, y)

    companion object {
        val ZERO = Vec2(0f, 0f)
    }
}

/**
 * Matemática de zona morta e curva de resposta. Funções puras e testadas.
 */
object AxisMath {

    /**
     * Zona morta escalonada de um eixo: abaixo de [deadzone] dá 0 e o resto é
     * reesticado para 0..1, sem o salto que uma zona morta simples cria.
     */
    fun deadzone(value: Float, deadzone: Float): Float {
        val dz = deadzone.coerceIn(0f, AxisSettings.DEADZONE_MAX)
        val mag = abs(value).coerceAtMost(1f)
        if (mag <= dz) return 0f
        return sign(value) * ((mag - dz) / (1f - dz))
    }

    /**
     * Zona morta radial de um analógico: compara o comprimento do vetor (não
     * cada eixo), então a diagonal não fica "grudada" nos eixos. O vetor sai
     * limitado ao círculo unitário.
     */
    fun radialDeadzone(v: Vec2, deadzone: Float): Vec2 {
        val len = v.length
        if (len == 0f || !len.isFinite()) return Vec2.ZERO
        val scaled = deadzone(min(len, 1f), deadzone)
        if (scaled == 0f) return Vec2.ZERO
        val k = scaled / len
        return Vec2(v.x * k, v.y * k)
    }

    /** Curva de resposta: sinal(v)·|v|^expoente, com |v| ≤ 1. */
    fun curve(value: Float, exponent: Float): Float {
        val e = exponent.finiteOr(1f).coerceIn(AxisSettings.EXPONENT_MIN, AxisSettings.EXPONENT_MAX)
        val mag = abs(value).coerceAtMost(1f)
        if (mag == 0f) return 0f
        return sign(value) * mag.pow(e)
    }

    /**
     * Pipeline completo de um analógico: zona morta radial, curva aplicada ao
     * comprimento (mantém a direção), sensibilidade, limite ao círculo e
     * inversão.
     */
    fun processStick(raw: Vec2, settings: AxisSettings): Vec2 {
        val s = settings.sanitized()
        val dz = radialDeadzone(raw, s.deadzone)
        val len = dz.length
        if (len == 0f) return Vec2.ZERO
        var out = curve(len, s.effectiveExponent) * s.sensitivity
        if (out > 1f) out = 1f
        val k = out / len
        val x = dz.x * k * if (s.invertX) -1f else 1f
        val y = dz.y * k * if (s.invertY) -1f else 1f
        return Vec2(x, y)
    }

    /** Pipeline de um gatilho (0..1). */
    fun processTrigger(raw: Float, settings: AxisSettings): Float {
        val s = settings.sanitized()
        val v = deadzone(raw.finiteOr(0f).coerceIn(0f, 1f), s.deadzone)
        return (curve(v, s.effectiveExponent) * s.sensitivity).coerceIn(0f, 1f)
    }

    /** Pontos (entrada, saída) da curva de um eixo, para o gráfico de prévia. */
    fun responseSamples(settings: AxisSettings, count: Int = 64): List<Vec2> {
        val s = settings.sanitized()
        return (0..count).map { i ->
            val input = i / count.toFloat()
            val out = (curve(deadzone(input, s.deadzone), s.effectiveExponent) * s.sensitivity).coerceIn(0f, 1f)
            Vec2(input, out)
        }
    }

    /**
     * Posição do dedo de um analógico virtual, em pixels do jogo: centro
     * normalizado mais a deflexão vezes o raio (fração do lado menor).
     */
    fun stickPointer(target: TouchTarget, deflection: Vec2, width: Int, height: Int): Vec2 {
        val r = target.radius * min(width, height)
        val len = deflection.length
        val k = if (len > 1f) 1f / len else 1f
        return Vec2(
            target.x * width + deflection.x * k * r,
            target.y * height + deflection.y * k * r,
        )
    }

    /**
     * Um passo do arrasto de câmera: move [position] pela deflexão vezes a
     * velocidade (fração do lado menor por segundo) durante [dtMs]. Devolve a
     * nova posição e se o dedo passou do raio e precisa ser recentrado.
     */
    fun cameraStep(
        position: Vec2,
        anchor: Vec2,
        deflection: Vec2,
        target: TouchTarget,
        dtMs: Long,
        width: Int,
        height: Int,
    ): Pair<Vec2, Boolean> {
        val minDim = min(width, height).toFloat()
        val step = target.speed * minDim * dtMs / 1000f
        val next = Vec2(position.x + deflection.x * step, position.y + deflection.y * step)
        val dist = hypot(next.x - anchor.x, next.y - anchor.y)
        val outside = dist > target.radius * minDim ||
            next.x < 0f || next.y < 0f || next.x >= width || next.y >= height
        return next to outside
    }

    /** Interpolação linear do swipe, t em 0..1. */
    fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t.coerceIn(0f, 1f)
}

/**
 * Encaixe da imagem do jogo no contêiner: mesmo cálculo do GuestFrame (escala
 * uniforme, centralizado). Puro para poder ser testado.
 */
data class GuestFit(val containerW: Float, val containerH: Float, val guestW: Int, val guestH: Int) {
    val factor: Float = if (guestW <= 0 || guestH <= 0 || containerW <= 0f || containerH <= 0f) {
        1f
    } else {
        min(containerW / guestW, containerH / guestH)
    }
    val left: Float = (containerW - guestW * factor) / 2f
    val top: Float = (containerH - guestH * factor) / 2f
    val width: Float get() = guestW * factor
    val height: Float get() = guestH * factor

    fun toGuest(x: Float, y: Float): Vec2 = Vec2((x - left) / factor, (y - top) / factor)
    fun containsHost(x: Float, y: Float): Boolean =
        x >= left && y >= top && x < left + width && y < top + height
}
