package fr.amnconseil.vigilis

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import kotlin.math.abs

/** Assemble des captures successives (défilement vertical) en une image longue. */
object Stitcher {
    private fun signatures(b: Bitmap, x0: Int, x1: Int): LongArray {
        val row = IntArray(b.width)
        return LongArray(b.height) { y ->
            b.getPixels(row, 0, b.width, 0, y, b.width, 1)
            var s = 0L; var x = x0
            while (x < x1) { val p = row[x]; s += ((p shr 16) and 255) * 3 + ((p shr 8) and 255) * 5 + (p and 255) * 2; x += 6 }
            s
        }
    }

    fun stitch(shots: List<Bitmap>): Bitmap {
        if (shots.size == 1) return shots[0]
        val w = shots[0].width; val h = shots[0].height
        val top = (h * 0.07).toInt()          // barre d'état / en-tête fixe
        val bottom = (h * 0.09).toInt()       // barre de navigation
        val x0 = (w * 0.08).toInt(); val x1 = (w * 0.85).toInt()   // ignore les barres de défilement
        val band = (h * 0.18).toInt()
        val segments = mutableListOf<Triple<Bitmap, Int, Int>>()   // bitmap, y début, y fin
        segments += Triple(shots[0], 0, h - bottom)
        var prevSig = signatures(shots[0], x0, x1)
        for (i in 1 until shots.size) {
            val b = shots[i]
            val sig = signatures(b, x0, x1)
            // cherche où la bande haute de b (sous l'en-tête) se trouve dans prev
            var bestP = -1; var best = Long.MAX_VALUE
            for (p in top until h - bottom - band) {
                var d = 0L; var k = 0
                while (k < band) { d += abs(prevSig[p + k] - sig[top + k]); if (d >= best) break; k += 2 }
                if (d < best) { best = d; bestP = p }
            }
            val start = if (bestP < 0) top else top + (h - bottom - bestP)
            if (start < h - bottom) segments += Triple(b, start.coerceAtLeast(top), h - bottom)
            prevSig = sig
        }
        val last = shots.last()
        segments += Triple(last, h - bottom, h)
        val total = segments.sumOf { it.third - it.second }
        val out = Bitmap.createBitmap(w, total, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        var y = 0
        for ((bmp, s, e) in segments) {
            c.drawBitmap(bmp, Rect(0, s, w, e), Rect(0, y, w, y + (e - s)), null)
            y += e - s
        }
        return out
    }
}
