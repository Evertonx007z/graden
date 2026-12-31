package com.graden.editor

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

/**
 * As transições de áudio, com os mesmos nomes do Premiere Pro. Só valem nas faixas de áudio; ficam guardadas em
 * [Clip.transition] do clipe que ENTRA no corte, como as transições de vídeo (o [Fx.type] é o [id] daqui).
 */
enum class AudioFade(val id: String, val label: String, val about: String) {
    GAIN(
        "audio_constant_gain", "Constant Gain",
        "Volume changes in a straight line. Best when both sides are the same sound; with different sounds it dips in the middle.",
    ),
    POWER(
        "audio_constant_power", "Constant Power",
        "Smooth and even loudness across the cut. The usual choice between two different sounds.",
    ),
    EXPONENTIAL(
        "audio_exponential", "Exponential Fade",
        "Curved fade: the old sound drops quickly and the new one comes up late.",
    );

    /** Ganho (0..1) de quem está entrando, no progresso [p] (0..1) da transição. */
    fun rise(p: Float): Float {
        if (p <= 0f) return 0f
        if (p >= 1f) return 1f
        return when (this) {
            GAIN -> p
            POWER -> sin(p * (PI / 2).toFloat())
            // A Adobe não publica a fórmula; esta curva exponencial é uma aproximação (20% no meio).
            EXPONENTIAL -> (16f.pow(p) - 1f) / 15f
        }
    }

    /** Ganho de quem está saindo: o espelho de [rise]. */
    fun fall(p: Float): Float = rise(1f - p)

    companion object {
        /** A transição de áudio de [fx], ou null se não houver (ou se for uma transição de vídeo). */
        fun of(fx: Fx?): AudioFade? = fx?.let { f -> values().firstOrNull { it.id == f.type } }
    }
}

/**
 * Uma transição de áudio já calculada sobre um corte. [pre] e [post] são quanto o clipe que entra começa antes do
 * corte e quanto o que sai continua depois dele (usando a sobra dos arquivos). Quando não há sobra nenhuma, os dois
 * são zero e o que acontece é um fade de saída até o corte seguido de um fade de entrada.
 */
class AudioCross(
    val fade: AudioFade,
    /** A duração pedida. */
    val durationUs: Long,
    val pre: Long,
    val post: Long,
    val outFrom: Long,
    val outLen: Long,
    val inFrom: Long,
    val inLen: Long,
) {
    val dips: Boolean get() = pre + post == 0L
    /** Quando tudo termina, na timeline. */
    val endUs: Long get() = inFrom + inLen

    fun outGain(us: Long): Float = fade.fall((us - outFrom).toFloat() / outLen)
    fun inGain(us: Long): Float = fade.rise((us - inFrom).toFloat() / inLen)
}

/** Menos sobra que isto não dá um crossfade que se ouça. */
private const val MIN_OVERLAP_US = 40_000L

/**
 * A transição de áudio no corte em [cutUs] da faixa [lane], ou null. A prévia e a exportação usam esta mesma conta.
 * Fica centrada no corte; se um lado não tiver sobra suficiente, ela desliza para o outro (como no Premiere).
 */
fun audioCrossAt(lane: Track, cutUs: Long, assets: Map<Int, MediaAsset>): AudioCross? {
    if (lane.video) return null
    val into = lane.clips.firstOrNull { it.startUs == cutUs } ?: return null
    val fx = into.transition ?: return null
    val fade = AudioFade.of(fx) ?: return null
    val from = lane.clips.firstOrNull { it.endUs == cutUs } ?: return null
    val source = assets[from.assetId] ?: return null
    val d = fx.durationUs.coerceAtMost(minOf(into.durationUs, from.durationUs)).coerceAtLeast(1L)
    // Sobra de áudio antes do início de quem entra e depois do fim de quem sai. Clipes com curva de velocidade não
    // são esticados, para não deformar a curva.
    val head = if (into.ramp.isEmpty()) (into.inUs / into.speed).toLong() else 0L
    val tail = if (from.ramp.isEmpty()) ((source.durationUs - from.outUs).coerceAtLeast(0L) / from.speed).toLong() else 0L
    var pre = minOf(d / 2, head)
    val post = minOf(d - pre, tail)
    pre = minOf(d - post, head)
    val overlap = pre + post
    if (overlap >= MIN_OVERLAP_US) return AudioCross(fade, d, pre, post, cutUs - pre, overlap, cutUs - pre, overlap)
    val half = (d / 2).coerceAtLeast(1L)
    return AudioCross(fade, d, 0L, 0L, cutUs - half, half, cutUs, half)
}

/** Tira os fades próprios dos clipes nos cortes [cuts]: ali quem manda é a transição (senão os dois se somam). */
fun Track.withoutFadesAt(cuts: Set<Long>): Track = copy(clips = clips.map { c ->
    var snd = c.snd
    if (c.startUs in cuts) snd = snd.copy(fadeInUs = 0L)
    if (c.endUs in cuts) snd = snd.copy(fadeOutUs = 0L)
    if (snd == c.snd) c else c.copy(snd = snd)
})
