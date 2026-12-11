package app.inknote.android

import android.app.Activity
import android.content.Intent
import app.inknote.core.capture.CaptureSession
import app.inknote.core.capture.InkJournal
import app.inknote.core.model.Clock
import app.inknote.core.model.Note

/**
 * Il foglio di una nota riaperta (D79): lo stesso foglio, con dentro la nota, la gomma e
 * "annulla".
 *
 * È un'Activity a parte, non un parametro del foglio, per due ragioni.
 *
 * 1. **Privacy.** Il foglio è esportato, compare sopra il blocco ed è cieco (D17,
 *    invariante 11). Se accettasse l'id di una nota, qualunque app — o il riquadro rapido a
 *    telefono bloccato — potrebbe chiedergli di mostrarla. Questa invece non è esportata,
 *    non compare sopra il blocco e ci si arriva solo dalla nota aperta, dentro l'app.
 * 2. **Velocità.** Il foglio nuovo resta com'era: niente archivio, niente attese (D20).
 *    La nota la legge la nota aperta, che l'ha già in mano, e la passa qui in memoria:
 *    niente database su questo percorso, e niente limite di dimensione di un `Intent`.
 *
 * Se il processo muore fra le due Activity la nota in memoria non c'è più, e il foglio si
 * chiude senza mostrarsi: si riapre con un tocco su "Modifica".
 */
class EditNoteActivity : CaptureActivity() {

    override val isEditing: Boolean get() = true

    override fun createSession(journal: InkJournal, clock: Clock): CaptureSession? {
        val note = pending ?: return null
        pending = null
        return CaptureSession.resume(note, journal, clock)
    }

    companion object {
        @Volatile private var pending: Note? = null

        fun open(from: Activity, note: Note) {
            pending = note
            from.startActivity(Intent(from, EditNoteActivity::class.java))
        }
    }
}
