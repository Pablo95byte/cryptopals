package app.inknote.core.store

import app.inknote.core.capture.InkJournal
import app.inknote.core.model.Note
import app.inknote.core.model.mergeNotes

/**
 * Porta l'inchiostro dal giornale di scrittura all'archivio.
 *
 * È il punto in cui le due metà del percorso si incontrano: la cattura scrive in
 * fretta e senza database (decisione D20), questo assorbe con calma quando nessuno
 * sta aspettando — all'avvio dell'app, o dopo la conferma.
 *
 * ## L'ordine delle operazioni è la correttezza
 *
 * Prima si salva, **poi** si svuota il giornale. Mai il contrario, e mai svuotarlo
 * "tanto poi salviamo": se il salvataggio non riesce, il giornale resta lì ed è
 * l'unica copia dell'inchiostro. Un giornale svuotato troppo presto è il solo modo
 * di perdere una nota con questo meccanismo.
 */
class JournalIngest(private val store: NoteStore) {

    /**
     * @param clearOnSuccess se svuotare il giornale dopo aver salvato tutto. Passare
     *   `false` serve a ispezionare senza consumare.
     */
    fun ingest(journal: InkJournal, clearOnSuccess: Boolean = true): IngestResult {
        val recovery = journal.recover()

        for (recovered in recovery.notes) {
            val existing = store.note(recovered.id)
            // La fusione, non la sostituzione: in archivio possono esserci tratti che
            // il giornale non ha mai visto, e viceversa. L'unione per id non perde
            // niente da nessuna delle due parti (decisione D8).
            val toSave = if (existing == null) recovered else mergedWithNewRevision(existing, recovered)
            store.save(toSave)
        }

        // Anche con zero note: dei byte illeggibili non diventeranno mai leggibili, e
        // lasciarli lì li farebbe rileggere e segnalare a ogni avvio.
        if (clearOnSuccess) journal.discard(recovery)

        return IngestResult(
            notesIngested = recovery.notes.size,
            hadTornTail = recovery.hadTornTail,
        )
    }
}

/**
 * La fusione, con la revisione che sale se il giornale ha portato qualcosa di nuovo.
 *
 * La revisione che il giornale ricostruisce conta i pezzi che ha visto, non quelli che
 * la nota aveva già: tre tratti aggiunti a una nota di cinquanta valgono 4, e il massimo
 * del merge restava 51. La nota cambiava senza che la revisione salisse, quindi la
 * scrittura non veniva riletta (D62) e un invio vecchio risultava ancora valido (D31).
 * Succedeva già a una nota scritta a cavallo di due assorbimenti; con le note riaperte
 * (D79) è il caso normale.
 */
internal fun mergedWithNewRevision(existing: Note, recovered: Note): Note {
    val merged = mergeNotes(existing, recovered)
    val changed = merged.strokes.toSet() != existing.strokes.toSet() ||
        merged.textClips.toSet() != existing.textClips.toSet() ||
        merged.photoClips.toSet() != existing.photoClips.toSet() ||
        merged.voiceClips.toSet() != existing.voiceClips.toSet()
    return if (changed) merged.copy(revision = maxOf(merged.revision, existing.revision + 1)) else merged
}

/**
 * @param hadTornTail `true` se il giornale era troncato, cioè un tratto si è perso
 *   con la morte del processo. Va portato fino all'interfaccia: meglio dirlo che
 *   lasciare che l'utente trovi una nota incompleta senza spiegazione.
 */
data class IngestResult(
    val notesIngested: Int,
    val hadTornTail: Boolean,
)
