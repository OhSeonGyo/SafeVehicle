package com.alpaco.safevehicle

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper


/**
 * 고객 목록과 상세 화면에서 사용하는 데이터베이스 한 행
 */
data class Customer(
    val id: Long,
    val studentName: String,
    val guardianName: String,
    val phone: String,
    val facePath: String,
    val kiiUserId: String? = null,
    val kiiAccountId: String? = null
)


/**
 * 고객 정보와 얼굴 사진 파일 경로를 보관하는 앱 내부 SQLite 저장소
 */
class CustomerDatabase(context: Context) : SQLiteOpenHelper(context, "safe_vehicle.db", null, 2) {
    /** 최초 생성 시 고객 테이블과 이름·전화번호 검색용 인덱스를 생성. */
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE customers (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                student_name TEXT NOT NULL,
                guardian_name TEXT NOT NULL,
                phone TEXT NOT NULL,
                face_path TEXT NOT NULL,
                kii_user_id TEXT,
                kii_account_id TEXT,
                created_at INTEGER NOT NULL
            )""".trimIndent()
        )
        db.execSQL("CREATE INDEX customers_name_idx ON customers(student_name)")
        db.execSQL("CREATE INDEX customers_phone_idx ON customers(phone)")
    }

    /** Kii 계정 식별자를 기존 고객 행에 추가. */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE customers ADD COLUMN kii_user_id TEXT")
            db.execSQL("ALTER TABLE customers ADD COLUMN kii_account_id TEXT")
        }
    }

    /** 새 고객을 저장하고 자동 생성된 고객 ID를 반환. */
    fun insert(
        student: String,
        guardian: String,
        phone: String,
        facePath: String,
        kiiUserId: String,
        kiiAccountId: String
    ): Long {
        val values = ContentValues().apply {
            put("student_name", student)
            put("guardian_name", guardian)
            put("phone", phone)
            put("face_path", facePath)
            put("kii_user_id", kiiUserId)
            put("kii_account_id", kiiAccountId)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insertOrThrow("customers", null, values)
    }

    /** ID가 같은 고객의 이름, 연락처, 사진 경로를 갱신하고 변경 행 수를 반환. */
    fun update(customer: Customer): Int {
        val values = ContentValues().apply {
            put("student_name", customer.studentName)
            put("guardian_name", customer.guardianName)
            put("phone", customer.phone)
            put("face_path", customer.facePath)
            put("kii_user_id", customer.kiiUserId)
            put("kii_account_id", customer.kiiAccountId)
        }
        return writableDatabase.update(
            "customers", values,
            "id = ?", arrayOf(customer.id.toString()))
    }

    /** 고객 ID로 한 건을 조회하며 찾지 못하면 null을 반환. */
    fun getById(id: Long): Customer? = query("id = ?", arrayOf(id.toString())).firstOrNull()

    /** Kii 얼굴 인증 결과의 SDK 사용자 ID와 연결된 고객을 조회. */
    fun getByKiiUserId(userId: String): Customer? =
        query("kii_user_id = ?", arrayOf(userId)).firstOrNull()

    /** 탑승자 이름, 보호자명, 전화번호를 검색하고 이름순 결과를 반환. */
    fun search(text: String = ""): List<Customer> {
        val q = text.trim()

        if (q.isEmpty()) {
            return query()
        }

        val like = "%$q%"
        val digits = q.filter(Char::isDigit)
        val clauses = mutableListOf("student_name LIKE ?", "guardian_name LIKE ?", "phone LIKE ?")
        val args = mutableListOf(like, like, like)

        if (digits.isNotEmpty() && digits != q) {
            clauses += "REPLACE(REPLACE(phone, '-', ''), ' ', '') LIKE ?"
            args += "%$digits%"
        }
        return query(clauses.joinToString(" OR "), args.toTypedArray())
    }

    /** 등록된 전체 고객을 이름순으로 반환. */
    fun all(): List<Customer> = query()

    /** 지정한 고객 행을 삭제하고 후속 파일 정리에 필요한 사진 경로들을 반환. */
    fun delete(ids: Collection<Long>): List<String> {
        if (ids.isEmpty()) {
            return emptyList()
        }

        val marks = ids.joinToString(",") { "?" }
        val idArguments = ids.map(Long::toString).toTypedArray()
        val paths = query("id IN ($marks)", idArguments).map(Customer::facePath)

        writableDatabase.delete("customers", "id IN ($marks)", idArguments)
        return paths
    }

    /** 고객 테이블의 모든 행을 삭제하고 사진 파일 경로들을 반환. */
    fun deleteAll(): List<String> {
        val paths = all().map(Customer::facePath)
        writableDatabase.delete("customers", null, null)
        return paths
    }

    /** 선택 조건으로 조회해 cursor 열을 Customer 모델 목록으로 변환. */
    private fun query(where: String? = null, args: Array<String> = emptyArray()): List<Customer> {
        val result = mutableListOf<Customer>()
        val selectionArguments = if (where == null) {
            null
        } else {
            args
        }

        readableDatabase.query(
            "customers",
            arrayOf("id", "student_name", "guardian_name", "phone", "face_path", "kii_user_id", "kii_account_id"),
            where,
            selectionArguments,
            null,
            null,
            "student_name COLLATE NOCASE ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result += Customer(
                    cursor.getLong(0),
                    cursor.getString(1),
                    cursor.getString(2),
                    cursor.getString(3),
                    cursor.getString(4),
                    cursor.getString(5),
                    cursor.getString(6)
                )
            }
        }
        return result
    }
}
