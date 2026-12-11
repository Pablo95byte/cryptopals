package app.inknote.core.capture

import app.inknote.core.model.Note
import app.inknote.core.model.NoteId
import app.inknote.core.model.PhotoClip
import app.inknote.core.model.PhotoClipId
import app.inknote.core.model.StrokeId
import app.inknote.core.model.TextClip
import app.inknote.core.model.TextClipId
import app.inknote.core.model.VoiceClip
import app.inknote.core.model.VoiceClipId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Riaprire una nota vecchia, la gomma e "annulla" (D79). */
class EditSessionTest {

    private val clock = FakeClock(now = 50_000L)
    private val sink = InMemoryInkJournalSink()
    private val journal = InkJournal(sink)

    /** Una nota già in archivio: due tratti lontani fra loro, un testo, una foto, una registrazione. */
    private val saved = Note(
        id = NoteId("vecchia"),
        canvas = CANVAS,
        strokes = listOf(
            stroke("a", createdAt = 1_000L),
            stroke("b", createdAt = 2_000L).copy(
                points = listOf(
                    app.inknote.core.model.InkPoint(x = 200f, y = 400f),
                    app.inknote.core.model.InkPoint(x = 260f, y = 410f),
                ),
            ),
        ),
        textClips = listOf(TextClip(id = TextClipId("t"), writtenAt = 2_500L, text = "latte")),
        photoClips = listOf(PhotoClip(id = PhotoClipId("p"), takenAt = 2_600L, path = "photos/p.jpg")),
        voiceClips = listOf(VoiceClip(id = VoiceClipId("v"), recordedAt = 2_700L, durationMs = 3_000, audioPath = "voice/v.m4a")),
        createdAt = 1_000L,
        updatedAt = 2_700L,
        revision = 9L,
    )

    private fun resume() = CaptureSession.resume(saved, journal, clock)

    private fun CaptureSession.write() {
        beginStroke(BIRO)
        repeat(5) { addSample(x = 100f + it * 4f, y = 300f, pressure = 0.5f, tMs = it * 12) }
        endStroke()
    }

    @Test
    fun `una nota riaperta mostra ciò che aveva, e il giornale resta vuoto finché non si scrive`() {
        val session = resume()

        assertEquals(saved.id, session.noteId)
        assertEquals(saved.canvas, session.canvas)
        assertEquals(listOf("a", "b"), session.visibleStrokes.map { it.id.value })
        assertEquals("latte", session.currentText)
        assertFalse(session.isEmpty)
        assertTrue(journal.read().records.isEmpty(), "riaprire non è scrivere: niente nel giornale")
    }

    @Test
    fun `ciò che si aggiunge va nel giornale con l'id e la nascita della nota`() {
        val session = resume()

        session.write()

        val record = journal.read().records.single()
        assertEquals(saved.id, record.noteId)
        assertEquals(saved.createdAt, record.noteCreatedAt)
        assertEquals(saved.canvas, record.canvas)
    }

    @Test
    fun `la revisione di una nota riaperta parte da quella salvata e sale`() {
        val session = resume()
        session.write()

        assertTrue(session.note().revision > saved.revision)
    }

    @Test
    fun `la gomma cancella il tratto che tocca e lascia gli altri`() {
        val session = resume()

        val erased = session.eraseAt(x = 230f, y = 405f, radius = 12f)

        assertEquals(listOf(StrokeId("b")), erased)
        assertEquals(listOf("a"), session.visibleStrokes.map { it.id.value })
        // Il tratto non sparisce: riceve il tombstone (D8).
        assertTrue(session.note().strokes.single { it.id.value == "b" }.isDeleted)
    }

    @Test
    fun `la gomma lontana dall'inchiostro non cancella niente e non scrive nel giornale`() {
        val session = resume()

        assertTrue(session.eraseAt(x = 340f, y = 20f, radius = 12f).isEmpty())
        assertTrue(journal.read().records.isEmpty())
        assertFalse(session.canUndo)
    }

    @Test
    fun `un tratto cancellato sopravvive alla morte del processo come tombstone`() {
        resume().eraseAt(x = 230f, y = 405f, radius = 12f)

        val recovered = journal.recover().notes.single()

        val stroke = recovered.strokes.single()
        assertEquals("b", stroke.id.value)
        assertTrue(stroke.isDeleted)
        assertEquals(saved.strokes[1].points, stroke.points, "il tombstone porta il tratto intero")
    }

    @Test
    fun `annulla cancella l'ultimo tratto scritto`() {
        val session = resume()
        session.write()

        assertTrue(session.undo())

        assertEquals(listOf("a", "b"), session.visibleStrokes.map { it.id.value })
        assertFalse(session.canUndo)
        assertFalse(session.undo())
    }

    @Test
    fun `annulla dopo la gomma rimette il tratto, con un id nuovo e gli stessi campioni`() {
        val session = resume()
        session.eraseAt(x = 230f, y = 405f, radius = 12f)

        session.undo()

        val restored = session.visibleStrokes.single { it.id.value != "a" }
        assertNotEquals(StrokeId("b"), restored.id, "un tombstone non si toglie: il tratto torna come nuovo")
        assertEquals(saved.strokes[1].points, restored.points)
        assertEquals(saved.strokes[1].createdAt, restored.createdAt, "torna nello stesso punto dell'ordine")
        // E il giornale lo sa: recuperando, il vecchio è cancellato e il nuovo c'è.
        val recovered = journal.recover().notes.single()
        assertEquals(1, recovered.visibleStrokes.size)
        assertEquals(restored.id, recovered.visibleStrokes.single().id)
    }

    @Test
    fun `correggere il testo di una nota con due pezzi li sostituisce con uno solo`() {
        val twoTexts = saved.copy(
            textClips = saved.textClips + TextClip(id = TextClipId("siri"), writtenAt = 2_800L, text = "pane"),
        )
        val session = CaptureSession.resume(twoTexts, journal, clock)
        assertEquals("latte\npane", session.currentText)

        session.commitText("latte\npane\nuova")

        val note = session.note()
        assertEquals("latte\npane\nuova", note.typedText)
        assertEquals(1, note.visibleTextClips.size)
        assertEquals(2, note.textClips.count { it.isDeleted })
    }

    @Test
    fun `lo stesso testo non produce niente`() {
        val session = resume()

        session.commitText("latte")

        assertTrue(journal.read().records.isEmpty())
    }

    @Test
    fun `una foto e una registrazione della nota si possono togliere`() {
        val session = resume()

        assertTrue(session.removePhoto(PhotoClipId("p")))
        assertTrue(session.removeVoice(VoiceClipId("v")))
        assertFalse(session.removePhoto(PhotoClipId("p")), "due volte non si toglie")

        val recovered = journal.recover().notes.single()
        assertTrue(recovered.photoClips.single().isDeleted)
        assertTrue(recovered.voiceClips.single().isDeleted)
    }

    @Test
    fun `i record dei tratti normali restano alla versione 2, solo la gomma usa la 4`() {
        val session = resume()
        session.write()
        val afterInk = sink.readAll()
        assertEquals(2, afterInk[0].toInt(), "un'app precedente deve continuare a leggere i tratti")

        session.eraseAt(x = 230f, y = 405f, radius = 12f)
        val erasedRecord = sink.readAll().copyOfRange(afterInk.size, sink.readAll().size)
        assertEquals(4, erasedRecord[0].toInt())
    }
}
