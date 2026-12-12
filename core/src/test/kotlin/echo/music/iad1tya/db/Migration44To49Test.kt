package echo.music.iad1tya.db

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class Migration44To49Test {
  @Test
  fun migratesV44DatabaseToV49UsingSharedMigrations() {
    assertTrue(
      "ALL_MIGRATIONS must include 48->49",
      InternalDatabase.ALL_MIGRATIONS.any { it.startVersion == 48 && it.endVersion == 49 },
    )

    val context = RuntimeEnvironment.getApplication()
    val dbFile = context.getDatabasePath(InternalDatabase.DB_NAME)
    dbFile.parentFile?.mkdirs()
    if (dbFile.exists()) {
      dbFile.delete()
    }

    createDatabaseFromSchemaJson(dbFile, loadSchemaFile("44.json"))

    val v44Db = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
    v44Db.use { db ->
      db.execSQL(
        """
        INSERT INTO song (
          id, title, duration, liked, totalPlayTime
        ) VALUES ('song-44', 'Test Song', 180, 1, 5000)
        """.trimIndent(),
      )
      assertEquals(44, db.version)
    }

    val roomDb =
      Room.databaseBuilder(context, InternalDatabase::class.java, InternalDatabase.DB_NAME)
        .addMigrations(*InternalDatabase.ALL_MIGRATIONS)
        .build()
    try {
      val migratedDb = roomDb.openHelper.writableDatabase
      assertEquals(49, migratedDb.version)

      migratedDb.query("SELECT id, title FROM song WHERE id = 'song-44'").use { cursor ->
        assertTrue("Migrated song row should still exist", cursor.moveToFirst())
        assertEquals("Test Song", cursor.getString(1))
      }
    } finally {
      roomDb.close()
      dbFile.delete()
    }
  }

  private fun loadSchemaFile(fileName: String): JSONObject {
    val candidates =
      listOf(
        File("schemas/echo.music.iad1tya.db.InternalDatabase/$fileName"),
        File("core/schemas/echo.music.iad1tya.db.InternalDatabase/$fileName"),
      )
    val schemaFile =
      candidates.firstOrNull { it.isFile }
        ?: error("Schema file $fileName not found in: ${candidates.map { it.absolutePath }}")
    return JSONObject(schemaFile.readText())
  }

  private fun createDatabaseFromSchemaJson(dbFile: File, root: JSONObject) {
    val database = root.getJSONObject("database")
    val dbVersion = database.getInt("version")
    val sqliteDb = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
    sqliteDb.use { db ->
      val entities = database.getJSONArray("entities")
      for (i in 0 until entities.length()) {
        val entity = entities.getJSONObject(i)
        val tableName = entity.getString("tableName")
        val createSql = entity.getString("createSql").replace("\${TABLE_NAME}", tableName)
        db.execSQL(createSql)

        val indices = entity.optJSONArray("indices")
        if (indices != null) {
          for (j in 0 until indices.length()) {
            val indexSql =
              indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", tableName)
            db.execSQL(indexSql)
          }
        }
      }

      val views = database.optJSONArray("views")
      if (views != null) {
        for (i in 0 until views.length()) {
          val view = views.getJSONObject(i)
          val viewName = view.getString("viewName")
          val createSql = view.getString("createSql").replace("\${VIEW_NAME}", viewName)
          db.execSQL(createSql)
        }
      }

      val setupQueries = database.optJSONArray("setupQueries")
      if (setupQueries != null) {
        for (i in 0 until setupQueries.length()) {
          db.execSQL(setupQueries.getString(i))
        }
      }

      db.version = dbVersion
    }
  }
}
