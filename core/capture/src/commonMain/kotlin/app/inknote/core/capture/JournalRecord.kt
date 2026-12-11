package app.inknote.core.capture

import app.inknote.core.model.CanvasSize
import app.inknote.core.model.NoteId
import app.inknote.core.model.Pen
import app.inknote.core.model.PenKind
import app.inknote.core.model.Stroke
import app.inknote.core.model.StrokeId
import app.inknote.core.model.StrokePointCodec
import app.inknote.core.model.PhotoClip
import app.inknote.core.model.PhotoClipId
import app.inknote.core.model.TextClip
import app.inknote.core.model.TextClipId
import app.inknote.core.model.VoiceClip
import app.inknote.core.model.VoiceClipId

/**
 * Un tratto e il contesto minimo per ricostruire la nota che lo contiene.
 *
 * Ogni record è **autosufficiente**: porta con sé l'id della nota, il suo istante di
 * creazione e la dimensione del foglio. Sono una ventina di byte ridondanti per
 * tratto, e servono perché un giornale deve essere recuperabile da solo, anche
 * quando la nota non è mai arrivata al database — che è proprio il caso per cui
 * esiste.
 */
data class JournalRecord(
    val noteId: NoteId,
    val noteCreatedAt: Long,
    val canvas: CanvasSize,
    val item: JournalItem,
) {
    constructor(noteId: NoteId, noteCreatedAt: Long, canvas: CanvasSize, stroke: Stroke) :
        this(noteId, noteCreatedAt, canvas, JournalItem.Ink(stroke))

    /** Il tratto, se questo record ne porta uno. */
    val stroke: Stroke? get() = (item as? JournalItem.Ink)?.stroke
}

/**
 * Cosa può finire nel giornale: un tratto, un testo digitato, una foto (D38), una
 * registrazione (D63).
 *
 * Testo e foto passano dal giornale per la stessa ragione dei tratti: sono al sicuro
 * da quando esistono, non da quando l'utente conferma (D5, D20). Un testo corretto
 * arriva due volte — la versione vecchia col tombstone e quella nuova — e il recupero
 * le fonde per id.
 */
sealed interface JournalItem {
    data class Ink(val stroke: Stroke) : JournalItem
    data class Text(val clip: TextClip) : JournalItem
    data class Photo(val clip: PhotoClip) : JournalItem
    data class Voice(val clip: VoiceClip) : JournalItem
}

/**
 * Formato su disco del giornale.
 *
 * ## Come sopravvive a un processo ucciso a metà scrittura
 *
 * Ogni record è `versione | lunghezza | checksum | contenuto`. Chi legge si ferma al
 * primo record che non torna — header incompleto, lunghezza oltre i byte
 * disponibili, checksum sbagliato — e **tiene tutti quelli precedenti**. Un tratto
 * scritto a metà costa quel tratto, non il giornale.
 *
 * Senza lunghezza e checksum non si distingue "file finito" da "scrittura
 * interrotta", e l'unica alternativa sarebbe scartare tutto al primo dubbio.
 */
internal object JournalCodec {

    /**
     * La versione più alta che questo codice sa leggere. La 1 portava solo tratti; la 2
     * aggiunge un byte di tipo davanti al contenuto (D38); la 3 aggiunge le registrazioni
     * (D63); la 4 aggiunge il tombstone di un tratto, cioè la gomma (D79). Si continuano a
     * leggere tutte le precedenti.
     *
     * Ogni record si scrive con la versione **più bassa che lo sa esprimere**: tratti,
     * testi e foto restano alla 2, solo le registrazioni vanno alla 3. Così un'app più
     * vecchia — un ripristino, un ritorno a una build precedente di TestFlight — legge
     * tutto ciò che capisce, e davanti a una registrazione si ferma senza consumarla.
     * Un tipo nuovo dentro la versione 2, invece, per lei sarebbe spazzatura: lo
     * salterebbe, e lo svuotamento lo cancellerebbe.
     */
    const val VERSION: Int = 4

    private const val VERSION_VOICE = 3
    private const val VERSION_ERASE = 4
    private const val VERSION_BASE = 2

    private const val KIND_INK = 1
    private const val KIND_TEXT = 2
    private const val KIND_PHOTO = 3
    private const val KIND_VOICE = 4
    private const val KIND_INK_ERASED = 5
    private const val HEADER_BYTES = 9 // versione (1) + lunghezza (4) + checksum (4)

    fun encode(record: JournalRecord): ByteArray {
        val payload = ByteWriter()
        payload.putString(record.noteId.value)
        payload.putLong(record.noteCreatedAt)
        payload.putFloat(record.canvas.width)
        payload.putFloat(record.canvas.height)
        when (val item = record.item) {
            is JournalItem.Ink -> {
                val erasedAt = item.stroke.deletedAt
                if (erasedAt == null) {
                    payload.putByte(KIND_INK)
                    payload.putStroke(item.stroke)
                } else {
                    // Il tratto intero e il suo tombstone: chi recupera il giornale non deve
                    // aver bisogno dell'archivio per sapere di che tratto si parla.
                    payload.putByte(KIND_INK_ERASED)
                    payload.putStroke(item.stroke)
                    payload.putLong(erasedAt)
                }
            }
            is JournalItem.Text -> {
                payload.putByte(KIND_TEXT)
                payload.putString(item.clip.id.value)
                payload.putLong(item.clip.writtenAt)
                payload.putString(item.clip.text)
                payload.putLong(item.clip.deletedAt ?: NO_TIME)
            }
            is JournalItem.Photo -> {
                payload.putByte(KIND_PHOTO)
                payload.putString(item.clip.id.value)
                payload.putLong(item.clip.takenAt)
                payload.putString(item.clip.path)
                payload.putLong(item.clip.deletedAt ?: NO_TIME)
            }
            is JournalItem.Voice -> {
                payload.putByte(KIND_VOICE)
                payload.putString(item.clip.id.value)
                payload.putLong(item.clip.recordedAt)
                payload.putInt(item.clip.durationMs)
                payload.putString(item.clip.audioPath ?: "")
                payload.putString(item.clip.transcript ?: "")
                payload.putByte(if (item.clip.transcript != null) 1 else 0)
                payload.putLong(item.clip.deletedAt ?: NO_TIME)
            }
        }
        val body = payload.toByteArray()

        val out = ByteWriter()
        out.putByte(versionFor(record.item))
        out.putInt(body.size)
        out.putInt(checksum(body))
        out.putRaw(body)
        return out.toByteArray()
    }

    /** La versione più bassa che sa esprimere il record (vedi [VERSION]). */
    private fun versionFor(item: JournalItem): Int = when {
        item is JournalItem.Voice -> VERSION_VOICE
        item is JournalItem.Ink && item.stroke.isDeleted -> VERSION_ERASE
        else -> VERSION_BASE
    }

    /**
     * Legge tutti i record leggibili, in ordine.
     *
     * ## Un record rotto non nasconde quelli dopo
     *
     * Il caso vero non è solo la coda troncata. Il processo muore a metà di un
     * tratto, e all'apertura successiva la nuova sessione **scrive in coda, dopo i
     * byte rotti**. Fermarsi al primo record illeggibile renderebbe invisibili tutti i
     * tratti scritti dopo — e l'assorbimento, svuotando il giornale, li cancellerebbe.
     * Quindi davanti a un record che non torna si avanza di un byte e si cerca il
     * prossimo record valido: lunghezza plausibile **e** checksum giusto sul contenuto,
     * che per caso capita una volta su quattro miliardi.
     *
     * ## Un record di una versione futura non si consuma
     *
     * Un record con la cornice integra ma una versione che non conosciamo non è
     * spazzatura: l'ha scritto un'app più nuova. La lettura si ferma lì e
     * [JournalReadResult.consumedBytes] non lo include, così nessuno svuotamento può
     * cancellarlo (D13: una versione sconosciuta è un errore esplicito, non una
     * lettura approssimativa).
     */
    fun decodeAll(bytes: ByteArray): JournalReadResult {
        val records = ArrayList<JournalRecord>()
        var offset = 0
        var discarded = 0

        while (offset < bytes.size) {
            when (val frame = frameAt(bytes, offset)) {
                is Frame.Record -> {
                    records += frame.record
                    offset += frame.size
                }
                is Frame.Future -> return JournalReadResult(records, discarded, consumedBytes = offset)
                Frame.Damaged -> {
                    offset++
                    discarded++
                }
            }
        }

        return JournalReadResult(records, discarded, consumedBytes = bytes.size)
    }

    private fun frameAt(bytes: ByteArray, offset: Int): Frame {
        if (bytes.size - offset < HEADER_BYTES) return Frame.Damaged

        val version = bytes[offset].toInt()
        val reader = ByteReader(bytes, offset + 1)
        val length = reader.int()
        val expectedChecksum = reader.int()
        if (length < 0 || length > bytes.size - offset - HEADER_BYTES) return Frame.Damaged

        val body = bytes.copyOfRange(offset + HEADER_BYTES, offset + HEADER_BYTES + length)
        if (checksum(body) != expectedChecksum) return Frame.Damaged

        if (version > VERSION) return Frame.Future
        if (version < 1) return Frame.Damaged

        val record = runCatching { decodeBody(body, version) }.getOrNull() ?: return Frame.Damaged
        return Frame.Record(record, size = HEADER_BYTES + length)
    }

    private sealed interface Frame {
        class Record(val record: JournalRecord, val size: Int) : Frame
        data object Future : Frame
        data object Damaged : Frame
    }

    private fun decodeBody(body: ByteArray, version: Int): JournalRecord {
        val reader = ByteReader(body, 0)
        val noteId = NoteId(reader.string())
        val noteCreatedAt = reader.long()
        val canvas = CanvasSize(reader.float(), reader.float())

        // La versione 1 non aveva il byte di tipo: portava solo tratti.
        val kind = if (version == 1) KIND_INK else reader.byte()
        val item = when (kind) {
            KIND_INK -> JournalItem.Ink(reader.stroke())
            KIND_INK_ERASED -> {
                require(version >= VERSION_ERASE) { "tombstone di un tratto in un record di versione $version" }
                val stroke = reader.stroke()
                JournalItem.Ink(stroke.copy(deletedAt = reader.long()))
            }
            KIND_TEXT -> JournalItem.Text(
                TextClip(
                    id = TextClipId(reader.string()),
                    writtenAt = reader.long(),
                    text = reader.string(),
                    deletedAt = reader.long().takeIf { it != NO_TIME },
                ),
            )
            KIND_PHOTO -> JournalItem.Photo(
                PhotoClip(
                    id = PhotoClipId(reader.string()),
                    takenAt = reader.long(),
                    path = reader.string(),
                    deletedAt = reader.long().takeIf { it != NO_TIME },
                ),
            )
            KIND_VOICE -> {
                require(version >= VERSION_VOICE) { "registrazione in un record di versione $version" }
                val id = VoiceClipId(reader.string())
                val recordedAt = reader.long()
                val durationMs = reader.int()
                val audioPath = reader.string().ifEmpty { null }
                val transcriptText = reader.string()
                val hasTranscript = reader.byte() == 1
                JournalItem.Voice(
                    VoiceClip(
                        id = id,
                        recordedAt = recordedAt,
                        durationMs = durationMs,
                        transcript = transcriptText.takeIf { hasTranscript },
                        audioPath = audioPath,
                        deletedAt = reader.long().takeIf { it != NO_TIME },
                    ),
                )
            }
            else -> error("tipo di record sconosciuto: $kind")
        }
        return JournalRecord(noteId, noteCreatedAt, canvas, item)
    }

    private fun ByteWriter.putStroke(stroke: Stroke) {
        putString(stroke.id.value)
        putInt(stroke.pen.color)
        putString(stroke.pen.kind.name)
        putFloat(stroke.pen.baseWidth)
        putLong(stroke.createdAt)
        putBytes(StrokePointCodec.encode(stroke.points))
    }

    private fun ByteReader.stroke(): Stroke {
        val strokeId = string()
        val penColor = int()
        val penKindName = string()
        val penBaseWidth = float()
        val strokeCreatedAt = long()
        val points = bytes()
        return Stroke(
            id = StrokeId(strokeId),
            pen = Pen(
                color = penColor,
                // Come nell'archivio: una punta sconosciuta viene da una versione più
                // nuova dell'app, e il tratto va recuperato comunque.
                kind = PenKind.entries.firstOrNull { it.name == penKindName } ?: PenKind.BALLPOINT,
                baseWidth = penBaseWidth,
            ),
            points = StrokePointCodec.decode(points),
            createdAt = strokeCreatedAt,
        )
    }

    /** "Nessun istante": un tombstone assente. Nessun istante vero vale Long.MIN_VALUE. */
    private const val NO_TIME = Long.MIN_VALUE

    /** FNV-1a a 32 bit: serve a scoprire una scrittura interrotta, non a firmare nulla. */
    internal fun checksum(bytes: ByteArray): Int {
        var hash = -0x7EE3623B // 2166136261
        for (byte in bytes) {
            hash = hash xor (byte.toInt() and 0xFF)
            hash *= 16777619
        }
        return hash
    }
}

/**
 * Esito della rilettura di un giornale.
 *
 * @param discardedBytes byte illeggibili saltati, in coda o in mezzo.
 * @param consumedBytes fin dove il giornale è stato letto per intero: è quanto si può
 *   togliere dalla testa dopo aver messo in archivio i [records]. I byte oltre — un
 *   record di una versione futura, o tratti arrivati dopo la lettura — non si toccano.
 */
data class JournalReadResult(
    val records: List<JournalRecord>,
    val discardedBytes: Int,
    val consumedBytes: Int,
) {
    /** `true` se una parte del giornale era illeggibile: un tratto si è perso. */
    val hadTornTail: Boolean get() = discardedBytes > 0
}

private class ByteWriter {
    private var buffer = ByteArray(128)
    private var size = 0

    fun putByte(value: Int) {
        ensure(1)
        buffer[size++] = value.toByte()
    }

    fun putInt(value: Int) {
        ensure(4)
        buffer[size++] = (value ushr 24).toByte()
        buffer[size++] = (value ushr 16).toByte()
        buffer[size++] = (value ushr 8).toByte()
        buffer[size++] = value.toByte()
    }

    fun putLong(value: Long) {
        putInt((value ushr 32).toInt())
        putInt(value.toInt())
    }

    fun putFloat(value: Float) = putInt(value.toRawBits())

    fun putBytes(value: ByteArray) {
        putInt(value.size)
        putRaw(value)
    }

    fun putString(value: String) = putBytes(value.encodeToByteArray())

    fun putRaw(value: ByteArray) {
        ensure(value.size)
        value.copyInto(buffer, size)
        size += value.size
    }

    fun toByteArray(): ByteArray = buffer.copyOf(size)

    private fun ensure(extra: Int) {
        if (size + extra <= buffer.size) return
        var capacity = buffer.size * 2
        while (capacity < size + extra) capacity *= 2
        buffer = buffer.copyOf(capacity)
    }
}

private class ByteReader(private val source: ByteArray, private var offset: Int) {

    fun int(): Int {
        require(offset + 4 <= source.size) { "record troncato" }
        val value = (source[offset].toInt() and 0xFF shl 24) or
            (source[offset + 1].toInt() and 0xFF shl 16) or
            (source[offset + 2].toInt() and 0xFF shl 8) or
            (source[offset + 3].toInt() and 0xFF)
        offset += 4
        return value
    }

    fun long(): Long = (int().toLong() and 0xFFFFFFFFL shl 32) or (int().toLong() and 0xFFFFFFFFL)

    fun float(): Float = Float.fromBits(int())

    fun byte(): Int {
        require(offset < source.size) { "record troncato" }
        return source[offset++].toInt() and 0xFF
    }

    fun bytes(): ByteArray {
        val length = int()
        require(length >= 0 && offset + length <= source.size) { "blocco troncato: $length byte" }
        val value = source.copyOfRange(offset, offset + length)
        offset += length
        return value
    }

    fun string(): String = bytes().decodeToString()
}
