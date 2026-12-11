package app.inknote.core.capture

import app.inknote.core.ink.InkConfig
import app.inknote.core.ink.StrokeBuilder
import app.inknote.core.model.CanvasSize
import app.inknote.core.model.Clock
import app.inknote.core.model.Note
import app.inknote.core.model.NoteId
import app.inknote.core.model.InkPoint
import app.inknote.core.model.Pen
import app.inknote.core.model.Stroke
import app.inknote.core.model.StrokeId
import app.inknote.core.model.orderStrokes
import app.inknote.core.model.PhotoClip
import app.inknote.core.model.PhotoClipId
import app.inknote.core.model.TextClip
import app.inknote.core.model.TextClipId
import app.inknote.core.model.orderPhotoClips
import app.inknote.core.model.orderTextClips
import app.inknote.core.model.VoiceClip
import app.inknote.core.model.VoiceClipId
import app.inknote.core.model.orderVoiceClips

/**
 * Una sessione di scrittura: dall'apertura del foglio alla conferma.
 *
 * Non conosce il database, non conosce la UI e non ha dipendenze da iniettare. È
 * quello che serve perché la superficie di cattura possa accettare il primo tocco
 * al primo fotogramma (decisioni D19 e D20).
 *
 * Ogni tratto chiuso viene consegnato al giornale prima di tornare al chiamante:
 * quando [endStroke] ritorna, quell'inchiostro è su disco oppure in coda per
 * andarci, a seconda di come la piattaforma scrive (D35).
 */
class CaptureSession(
    val canvas: CanvasSize,
    private val journal: InkJournal,
    private val clock: Clock,
    val noteId: NoteId = NoteId.random(),
    private val config: InkConfig = InkConfig.Default,
    val createdAt: Long = clock.nowMillis(),
) {

    private val strokes = ArrayList<Stroke>()
    private val textClips = ArrayList<TextClip>()
    private val photoClips = ArrayList<PhotoClip>()
    private val voiceClips = ArrayList<VoiceClip>()

    /**
     * Il testo digitato in questo foglio, nella sua ultima versione salvata. Su un foglio
     * nuovo è al più un pezzo; su una nota riaperta sono i pezzi visibili che la nota aveva
     * (un testo digitato più uno dettato a Siri, per esempio), e il campo li mostra uniti.
     */
    private val currentTexts = ArrayList<TextClip>()
    private var active: StrokeBuilder? = null

    /** La revisione della nota riaperta, o 0 per un foglio nuovo (D79). */
    private var baseRevision = 0L

    /** Quanti cambiamenti ha portato questa sessione: ciascuno è una revisione in più. */
    private var changes = 0

    /** Ciò che "annulla" sa disfare, dal più recente (D79). */
    private val history = ArrayList<Step>()

    private sealed interface Step {
        class Drawn(val id: StrokeId) : Step
        class Erased(val strokes: List<Stroke>) : Step
    }

    /**
     * Quante volte la scrittura sul giornale è fallita.
     *
     * Non è una statistica: se è maggiore di zero l'interfaccia deve avvisare, perché
     * il disco pieno è l'unico caso in cui la promessa "al sicuro dal primo tratto"
     * non vale. L'inchiostro resta comunque in memoria — vedi [endStroke].
     */
    var journalFailures: Int = 0
        private set

    val strokeCount: Int get() = strokes.size

    /** I tratti da disegnare adesso, nell'ordine di disegno: senza quelli cancellati. */
    val visibleStrokes: List<Stroke> get() = orderStrokes(strokes.filter { !it.isDeleted })

    /** Il testo del campo digitato, così come va mostrato. */
    val currentText: String? get() = when (currentTexts.size) {
        0 -> null
        1 -> currentTexts[0].text
        else -> currentTexts.joinToString("\n") { it.text.trim() }
    }

    /** Le foto e le registrazioni ancora presenti, per mostrarle sul foglio. */
    val visiblePhotoClips: List<PhotoClip> get() = orderPhotoClips(photoClips.filter { !it.isDeleted })
    val visibleVoiceClips: List<VoiceClip> get() = orderVoiceClips(voiceClips.filter { !it.isDeleted })

    /** `true` se "annulla" ha qualcosa da disfare. */
    val canUndo: Boolean get() = history.isNotEmpty()

    val isEmpty: Boolean get() = strokes.none { !it.isDeleted } && currentTexts.isEmpty() &&
        photoClips.none { !it.isDeleted } && voiceClips.none { !it.isDeleted }

    val isDrawing: Boolean get() = active != null

    /**
     * Inizia un tratto.
     *
     * @return `false` se un tratto è già in corso. Un secondo contatto mentre si
     *   scrive è il palmo della mano o un dito appoggiato, non un secondo tratto
     *   voluto: va ignorato, non disegnato.
     */
    fun beginStroke(pen: Pen, id: StrokeId = StrokeId.random()): Boolean {
        if (active != null) return false
        active = StrokeBuilder(pen = pen, startedAt = clock.nowMillis(), config = config, id = id)
        return true
    }

    /** Registra un campione nel tratto in corso. `false` se non c'è un tratto aperto. */
    fun addSample(x: Float, y: Float, pressure: Float, tMs: Int): Boolean =
        active?.add(x = x, y = y, pressure = pressure, tMs = tMs) ?: false

    /**
     * Chiude il tratto in corso e lo mette al sicuro nel giornale.
     *
     * @return il tratto, oppure `null` se non c'era nulla da chiudere.
     */
    fun endStroke(): Stroke? {
        val builder = active ?: return null
        active = null

        val stroke = builder.build() ?: return null
        strokes += stroke
        history += Step.Drawn(stroke.id)
        changes++

        // Se il giornale non accetta la scrittura — disco pieno, permessi — il tratto
        // resta comunque in memoria. Far sparire dallo schermo l'inchiostro appena
        // disegnato sarebbe il comportamento peggiore possibile: l'utente perde
        // fiducia nell'app e non saprà mai perché.
        runCatching {
            journal.record(
                JournalRecord(
                    noteId = noteId,
                    noteCreatedAt = createdAt,
                    canvas = canvas,
                    stroke = stroke,
                ),
            )
        }.onFailure { journalFailures++ }

        return stroke
    }

    /**
     * Mette al sicuro il testo digitato così com'è adesso (D38).
     *
     * Si chiama quando la tastiera si chiude, quando il foglio perde il fuoco, e dopo una
     * breve pausa nella digitazione. Se il testo è cambiato dall'ultima volta, la
     * versione vecchia va nel giornale col tombstone e la nuova come pezzo nuovo: il
     * testo resta immutabile come un tratto, e il recupero li fonde per id.
     *
     * @return il pezzo di testo corrente, o `null` se il campo è vuoto.
     */
    fun commitText(text: String): TextClip? {
        if (currentText == text) return currentTexts.lastOrNull()
        if (currentTexts.isEmpty() && text.isBlank()) return null

        // Il testo resta immutabile come un tratto: ogni pezzo che il campo mostrava va nel
        // giornale col tombstone, e il testo nuovo entra come pezzo nuovo (D8, D38).
        val now = clock.nowMillis()
        for (previous in currentTexts) {
            val deleted = previous.copy(deletedAt = now)
            textClips[textClips.indexOfFirst { it.id == previous.id }] = deleted
            journalItem(JournalItem.Text(deleted))
        }
        currentTexts.clear()
        changes++

        if (text.isBlank()) return null
        val clip = TextClip(id = TextClipId.random(), writtenAt = now, text = text)
        textClips += clip
        currentTexts += clip
        journalItem(JournalItem.Text(clip))
        return clip
    }

    /**
     * Aggiunge una foto già salvata su disco (D38).
     *
     * @param path percorso relativo del file, come lo leggerà l'archivio.
     */
    fun addPhoto(path: String, id: PhotoClipId = PhotoClipId.random()): PhotoClip {
        val clip = PhotoClip(id = id, takenAt = clock.nowMillis(), path = path)
        photoClips += clip
        changes++
        journalItem(JournalItem.Photo(clip))
        return clip
    }

    /**
     * Toglie una foto: la fotocamera è stata chiusa senza scattare.
     *
     * La foto entra nel giornale **prima** di aprire la fotocamera, perché mentre la
     * fotocamera è aperta il sistema può uccidere il nostro processo; se poi lo scatto non
     * arriva, qui se ne scrive il tombstone. Prende la foto intera e non l'id: dopo la
     * morte del processo la sessione nuova non la conosce, ma il giornale sì.
     */
    fun discardPhoto(clip: PhotoClip) {
        val deleted = clip.copy(deletedAt = clock.nowMillis())
        val index = photoClips.indexOfFirst { it.id == clip.id }
        if (index >= 0) photoClips[index] = deleted
        changes++
        journalItem(JournalItem.Photo(deleted))
    }

    /** Toglie una foto che la nota riaperta aveva già (D79). `false` se non c'era. */
    fun removePhoto(id: PhotoClipId): Boolean {
        val clip = photoClips.firstOrNull { it.id == id && !it.isDeleted } ?: return false
        discardPhoto(clip)
        return true
    }

    /** Toglie una registrazione (D79). Il file audio lo porta via l'eliminazione definitiva. */
    fun removeVoice(id: VoiceClipId): Boolean {
        val index = voiceClips.indexOfFirst { it.id == id && !it.isDeleted }
        if (index < 0) return false
        val deleted = voiceClips[index].copy(deletedAt = clock.nowMillis())
        voiceClips[index] = deleted
        changes++
        journalItem(JournalItem.Voice(deleted))
        return true
    }

    /**
     * Aggiunge una registrazione finita, già salvata su disco (D63).
     *
     * Entra nel giornale a registrazione chiusa, non all'inizio: un file audio
     * interrotto a metà non si riascolta, quindi non c'è niente da proteggere prima
     * (D25). La trascrizione arriva dopo, nell'archivio, fuori dal foglio.
     *
     * @param path percorso relativo del file, come lo leggerà l'archivio.
     */
    fun addVoice(
        path: String,
        durationMs: Int,
        recordedAt: Long = clock.nowMillis() - durationMs,
        id: VoiceClipId = VoiceClipId.random(),
    ): VoiceClip {
        val clip = VoiceClip(id = id, recordedAt = recordedAt, durationMs = durationMs.coerceAtLeast(0), audioPath = path)
        voiceClips += clip
        changes++
        journalItem(JournalItem.Voice(clip))
        return clip
    }

    private fun journalItem(item: JournalItem) {
        runCatching {
            journal.record(JournalRecord(noteId, createdAt, canvas, item))
        }.onFailure { journalFailures++ }
    }

    /** Butta via il tratto in corso: gesto annullato, tocco accidentale. */
    fun cancelStroke() {
        active = null
    }

    /**
     * La gomma (D79): cancella i tratti che passano entro [radius] dal punto.
     *
     * Toglie **tratti interi**, non pezzi: tagliare un tratto vorrebbe dire modificarlo, e
     * un tratto non si modifica (invariante 1). Il tratto non sparisce dal modello: riceve
     * il tombstone, che va nel giornale come tutto il resto (D8).
     *
     * @return gli id dei tratti cancellati, vuoto se il punto non ne tocca nessuno.
     */
    fun eraseAt(x: Float, y: Float, radius: Float): List<StrokeId> {
        val hit = strokes.filter { !it.isDeleted && it.passesNear(x, y, radius) }
        if (hit.isEmpty()) return emptyList()
        erase(hit)
        history += Step.Erased(hit)
        return hit.map { it.id }
    }

    /**
     * Disfa l'ultimo gesto di questa sessione (D79): un tratto scritto si cancella, una
     * cancellazione si disfa rimettendo i tratti.
     *
     * Rimettere non toglie il tombstone — un tombstone non si toglie (invariante 15): il
     * tratto torna come tratto nuovo, con un id nuovo e gli stessi campioni, quindi nello
     * stesso punto dell'ordine di disegno.
     *
     * @return `false` se non c'era niente da disfare.
     */
    fun undo(): Boolean {
        val step = history.removeLastOrNull() ?: return false
        when (step) {
            is Step.Drawn -> {
                val stroke = strokes.firstOrNull { it.id == step.id && !it.isDeleted } ?: return true
                erase(listOf(stroke))
            }
            is Step.Erased -> for (original in step.strokes) {
                val restored = original.copy(id = StrokeId.random(), deletedAt = null)
                strokes += restored
                changes++
                journalItem(JournalItem.Ink(restored))
            }
        }
        return true
    }

    private fun erase(targets: List<Stroke>) {
        val now = clock.nowMillis()
        for (stroke in targets) {
            val deleted = stroke.copy(deletedAt = now)
            strokes[strokes.indexOfFirst { it.id == stroke.id }] = deleted
            changes++
            journalItem(JournalItem.Ink(deleted))
        }
    }

    private fun seed(note: Note) {
        strokes += note.strokes
        textClips += note.textClips
        currentTexts += note.visibleTextClips
        photoClips += note.photoClips
        voiceClips += note.voiceClips
        baseRevision = note.revision
    }

    companion object {
        /**
         * Riapre una nota già salvata, per continuare a scriverla (D79).
         *
         * La sessione ha lo stesso id, lo stesso foglio e lo stesso istante di nascita della
         * nota: ciò che aggiunge va nel giornale come per un foglio nuovo, e l'archivio lo
         * fonde con la copia che ha (D22). La nota arriva da chi chiama: questo modulo non
         * vede l'archivio (invariante 14).
         */
        fun resume(
            note: Note,
            journal: InkJournal,
            clock: Clock,
            config: InkConfig = InkConfig.Default,
        ): CaptureSession = CaptureSession(
            canvas = note.canvas,
            journal = journal,
            clock = clock,
            noteId = note.id,
            config = config,
            createdAt = note.createdAt,
        ).apply { seed(note) }
    }

    /** La nota così com'è adesso, nell'ordine di disegno canonico. */
    fun note(): Note {
        val ordered = orderStrokes(strokes)
        val latest = listOfNotNull(
            ordered.maxOfOrNull { it.createdAt },
            textClips.maxOfOrNull { it.deletedAt ?: it.writtenAt },
            photoClips.maxOfOrNull { it.takenAt },
            voiceClips.maxOfOrNull { it.recordedAt },
        ).maxOrNull()
        return Note(
            id = noteId,
            canvas = canvas,
            strokes = ordered,
            voiceClips = orderVoiceClips(voiceClips),
            textClips = orderTextClips(textClips),
            photoClips = orderPhotoClips(photoClips),
            createdAt = createdAt,
            updatedAt = latest ?: createdAt,
            revision = if (baseRevision > 0) {
                baseRevision + changes
            } else {
                ordered.size + textClips.size + photoClips.size + voiceClips.size + 1L
            },
        )
    }
}

/**
 * `true` se il tratto passa entro [radius] dal punto: la distanza dai suoi segmenti, più
 * metà dello spessore della punta, perché si tocca l'inchiostro e non la sua linea di mezzo.
 */
internal fun Stroke.passesNear(x: Float, y: Float, radius: Float): Boolean {
    val reach = radius + pen.baseWidth / 2f
    val reachSquared = reach * reach
    if (points.size == 1) return points[0].distanceSquaredTo(x, y) <= reachSquared
    for (i in 1 until points.size) {
        if (segmentDistanceSquared(points[i - 1], points[i], x, y) <= reachSquared) return true
    }
    return false
}

private fun InkPoint.distanceSquaredTo(x: Float, y: Float): Float {
    val dx = this.x - x
    val dy = this.y - y
    return dx * dx + dy * dy
}

private fun segmentDistanceSquared(a: InkPoint, b: InkPoint, x: Float, y: Float): Float {
    val dx = b.x - a.x
    val dy = b.y - a.y
    val lengthSquared = dx * dx + dy * dy
    if (lengthSquared == 0f) return a.distanceSquaredTo(x, y)
    val t = (((x - a.x) * dx + (y - a.y) * dy) / lengthSquared).coerceIn(0f, 1f)
    val px = a.x + t * dx - x
    val py = a.y + t * dy - y
    return px * px + py * py
}
