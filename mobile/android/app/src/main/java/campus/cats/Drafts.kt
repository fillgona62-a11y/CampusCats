package campus.cats

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Base64
import androidx.exifinterface.media.ExifInterface
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.UUID
import kotlin.math.max
import kotlin.math.roundToInt

internal data class PhotoBox(val left: Double, val top: Double, val right: Double, val bottom: Double) {
    companion object {
        val Full = PhotoBox(0.0, 0.0, 1.0, 1.0)
    }
}

internal fun readBoxes(array: JSONArray?): List<PhotoBox> {
    if (array == null) return emptyList()
    return (0 until array.length()).mapNotNull { index ->
        val box = array.optJSONArray(index) ?: return@mapNotNull null
        val values = (0..3).map(box::optDouble)
        if (values.any { it !in 0.0..1.0 } || values[2] <= 0 || values[3] <= 0 ||
            values[0] + values[2] > 1.000001 || values[1] + values[3] > 1.000001) {
            return@mapNotNull null
        }
        PhotoBox(values[0], values[1], minOf(1.0, values[0] + values[2]), minOf(1.0, values[1] + values[3]))
    }
}

@Entity(
    tableName = "drafts",
    indices = [Index(value = ["site", "legacyKey"], unique = true), Index(value = ["site", "owner"])]
)
internal data class DraftRecord(
    @PrimaryKey val id: String,
    val site: String,
    val owner: Long,
    val legacyKey: String?,
    val filename: String,
    val area: String,
    val note: String,
    val observed: String,
    val boxes: String,
    val latitude: Double?,
    val longitude: Double?,
    val accuracy: Double?,
    val requestId: String,
    val cloudPhoto: Boolean,
    val locationJson: String? = null,
)

@Entity(tableName = "public_snapshots", primaryKeys = ["site", "path"])
internal data class PublicSnapshot(val site: String, val path: String, val data: String)

@Dao
internal interface DraftDao {
    @Query("SELECT * FROM drafts WHERE site = :site AND (owner = 0 OR owner = :owner) ORDER BY observed DESC")
    fun observe(site: String, owner: Long): Flow<List<DraftRecord>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun store(draft: DraftRecord)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun importDraft(draft: DraftRecord): Long

    @Query("DELETE FROM drafts WHERE id = :id")
    suspend fun remove(id: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun cache(entry: PublicSnapshot)

    @Query("SELECT data FROM public_snapshots WHERE site = :site AND path = :path")
    suspend fun cached(site: String, path: String): String?
}

@Database(entities = [DraftRecord::class, PublicSnapshot::class], version = 2, exportSchema = false)
internal abstract class CampusDatabase : RoomDatabase() {
    abstract fun drafts(): DraftDao
}

internal class Drafts(private val context: Context) {
    private val db = Room.databaseBuilder(context, CampusDatabase::class.java, "campuscats-native.db")
        .addMigrations(object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE drafts ADD COLUMN locationJson TEXT")
            }
        }).build()
    private val dao = db.drafts()
    private val directory = File(context.filesDir, "draft_photos").apply { mkdirs() }

    fun observe(site: String, owner: Long) = dao.observe(site, owner)

    suspend fun cache(site: String, path: String, data: JSONObject) {
        val public = JSONObject(data.toString())
        public.remove("community_inbox")
        public.remove("favorite")
        public.remove("favorite_ids")
        dao.cache(PublicSnapshot(site, path, public.toString()))
    }

    suspend fun cached(site: String, path: String): JSONObject? =
        dao.cached(site, path)?.let(::JSONObject)

    fun readPhoto(record: DraftRecord): File = File(directory, record.filename)

    suspend fun save(record: DraftRecord, photo: File, imported: Boolean = false) = withContext(Dispatchers.IO) {
        val filename = UUID.randomUUID().toString() + ".jpg"
        val target = File(directory, filename)
        val staged = record.copy(filename = filename)
        try {
            photo.copyTo(target)
            if (imported) {
                if (dao.importDraft(staged) == -1L) target.delete()
            } else {
                dao.store(staged)
                if (record.filename.isNotBlank()) readPhoto(record).delete()
            }
        } catch (error: Exception) {
            target.delete()
            throw error
        }
    }

    suspend fun remove(record: DraftRecord) = withContext(Dispatchers.IO) {
        dao.remove(record.id)
        readPhoto(record).delete()
    }

    suspend fun legacy(site: String, json: JSONObject) = withContext(Dispatchers.IO) {
        val legacyId = json.getLong("id")
        val encoded = json.getString("photo")
        val encodedData = encoded.substringAfter("base64,", "")
        require(encoded.startsWith("data:image/jpeg;base64,") && encodedData.length in 1..9_000_000)
        val file = File.createTempFile("legacy-", ".jpg", context.cacheDir)
        try {
            file.writeBytes(Base64.decode(encodedData, Base64.DEFAULT))
            val check = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, check)
            require(check.outWidth > 0 && check.outHeight > 0)
            val boxes = readBoxes(json.optJSONArray("boxes"))
            val record = DraftRecord(
                id = UUID.randomUUID().toString(), site = site, owner = 0L,
                legacyKey = legacyId.toString(), filename = "", area = json.text("area"),
                note = json.text("note"), observed = json.text("observed_at").ifBlank { Instant.now().toString() },
                boxes = boxes.toJson().toString(),
                latitude = json.optDouble("latitude").takeIf(Double::isFinite),
                longitude = json.optDouble("longitude").takeIf(Double::isFinite),
                accuracy = json.optDouble("location_accuracy").takeIf(Double::isFinite),
                requestId = json.text("request_id").ifBlank { UUID.randomUUID().toString() },
                cloudPhoto = false,
                locationJson = json.optJSONObject("location")?.toString(),
            )
            save(record, file, imported = true)
        } finally {
            file.delete()
        }
    }
}

internal suspend fun preparePhoto(context: Context, uri: Uri): File = withContext(Dispatchers.IO) {
    val bitmap = if (Build.VERSION.SDK_INT >= 28) {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            val edge = max(info.size.width, info.size.height)
            val scale = minOf(1.0, 1600.0 / edge)
            decoder.setTargetSize(max(1, (info.size.width * scale).roundToInt()), max(1, (info.size.height * scale).roundToInt()))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            while (max(bounds.outWidth, bounds.outHeight) / inSampleSize > 2000) inSampleSize *= 2
        }
        val decoded = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: error("无法读取照片。")
        val orientation = context.contentResolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL
        val transform = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> transform.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> transform.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> transform.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { transform.setRotate(90f); transform.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> transform.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { transform.setRotate(-90f); transform.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> transform.setRotate(-90f)
        }
        Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, transform, true)
            .also { if (it !== decoded) decoded.recycle() }
    }
    var target: File? = null
    try {
        val output = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, 86, output)) { "无法保存照片。" }
        target = File.createTempFile("capture-", ".jpg", context.cacheDir)
        target.outputStream().use(output::writeTo)
        target
    } catch (error: Exception) {
        target?.delete()
        throw error
    } finally {
        bitmap.recycle()
    }
}

internal suspend fun photoData(file: File): String = withContext(Dispatchers.IO) {
    require(file.length() in 1..6_000_000) { "照片太大或已损坏，请重新选图。" }
    "data:image/jpeg;base64," + Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
}
