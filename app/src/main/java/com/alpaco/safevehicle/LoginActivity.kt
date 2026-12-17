package com.alpaco.safevehicle

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.text.method.HideReturnsTransformationMethod
import android.text.method.PasswordTransformationMethod
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.WindowInsetsCompat
import java.util.Locale
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import androidx.core.content.edit

/**
 * 로그인 화면
 */
class LoginActivity : Activity() {
    companion object {
        /** 새 설치 또는 구버전에서 한 번만 초기 계정을 적용했는지 기록하는 키 */
        private const val INITIAL_ACCOUNT_MIGRATED = "initial_account_migrated_v1"

        /** 앱 첫 실행에 제공할 기본 아이디 */
        private const val INITIAL_ID = "alpaco2027"

        /** 앱 첫 실행에 제공할 기본 비밀번호 */
        private const val INITIAL_PASSWORD = "Alpaco2027#"
    }

    /** 계정 아이디와 비밀번호 해시를 저장하는 앱 전용 설정 저장소 */
    private val prefs by lazy { getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE) }

    /** XML 입력 필드를 연결하고 초기 계정 마이그레이션, 보기 아이콘, 키보드 동작을 설정 */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = layoutInflater.inflate(R.layout.screen_login, null)
        setContentView(root)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, root).apply {
            isAppearanceLightStatusBars     = true
            isAppearanceLightNavigationBars = true
        }

        val scrollView = root.findViewById<ScrollView>(R.id.loginScroll)
        val login = root.findViewById<Button>(R.id.loginButton)

        val basePadding = intArrayOf(
            root.paddingLeft,
            root.paddingTop,
            root.paddingRight,
            root.paddingBottom
        )

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val systemBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )

            val imeVisible  = insets.isVisible(WindowInsetsCompat.Type.ime())
            val imeBottom   = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom

            view.setPadding(
                basePadding[0] + systemBars.left,
                basePadding[1] + systemBars.top,
                basePadding[2] + systemBars.right,
                basePadding[3] + maxOf(systemBars.bottom, imeBottom)
            )

            if (imeVisible && root.findViewById<EditText>(R.id.loginPassword).hasFocus()) {
                scrollView.post {
                    val buttonBottom    = login.bottom
                    val visibleBottom   = scrollView.scrollY + scrollView.height

                    if (buttonBottom > visibleBottom) {
                        val bottomGap = (16 * resources.displayMetrics.density).toInt()

                        scrollView.smoothScrollTo(
                            0,
                            buttonBottom - scrollView.height + bottomGap
                        )
                    }
                }
            }
            insets
        }

        ViewCompat.requestApplyInsets(root)

        val id = root.findViewById<EditText>(R.id.loginId).apply {
            filters = arrayOf(
                InputFilter { source, _, _, _, _, _ -> source?.toString()?.lowercase(Locale.ROOT) },
                InputFilter.LengthFilter(20)
            )
            imeOptions = EditorInfo.IME_ACTION_NEXT
        }

        if (!prefs.getBoolean(INITIAL_ACCOUNT_MIGRATED, false)) {
            // One-time migration changes only local credentials; customer data and settings remain intact.
            saveAccount(INITIAL_ID, INITIAL_PASSWORD)
            prefs.edit {
                putBoolean(MainActivity.KEY_LOGGED_IN, false)
                    .putBoolean(INITIAL_ACCOUNT_MIGRATED, true)
            }
        }

        id.setText(prefs.getString("account_id", INITIAL_ID) ?: INITIAL_ID)
        id.setSelection(id.text.length)

        val password = root.findViewById<EditText>(R.id.loginPassword).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }

        val savedSalt = prefs.getString("password_salt", "").orEmpty()
        val savedHash = prefs.getString("password_hash", "").orEmpty()

        if (passwordMatches(savedHash, savedSalt, INITIAL_PASSWORD)) {
            password.setText(INITIAL_PASSWORD)
        }

        val eye     = root.findViewById<ImageButton>(R.id.loginPasswordEye)
        val error   = root.findViewById<TextView>(R.id.loginError)

        eye.setOnClickListener {
            val show = password.transformationMethod is PasswordTransformationMethod
            val cursor = password.selectionStart.coerceAtLeast(0)

            password.transformationMethod = if (show) {
                HideReturnsTransformationMethod.getInstance()
            } else {
                PasswordTransformationMethod.getInstance()
            }

            eye.setImageResource(if (show) {
                R.drawable.ic_visibility
            } else {
                R.drawable.ic_visibility_off
            })

            eye.contentDescription = getString(
                if (show) {
                    R.string.password_hide
                } else {
                    R.string.password_show
                }
            )

            password.setSelection(cursor.coerceAtMost(password.text.length))
        }

        id.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_NEXT) {
                password.requestFocus()
                true
            } else {
                false
            }
        }

        val submit = { signIn(id, password, error) }
        login.setOnClickListener { submit() }

        password.setOnEditorActionListener { _, action, event ->
            val done = action == EditorInfo.IME_ACTION_DONE ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP)

            if (done) {
                submit()
                true
            } else {
                false
            }
        }
    }

    /** 입력 규칙과 저장된 로컬 계정을 검사한 뒤 인증 성공 시 메인 화면으로 이동 */
    private fun signIn(idField: EditText, passwordField: EditText, error: TextView) {
        val id          = idField.text.toString().trim()
        val password    = passwordField.text.toString()

        when {
            !Regex("^(?=.*[a-z])(?=.*[0-9])[a-z0-9]{6,20}$").matches(id) ->
                error.setText(R.string.login_error_id)

            !validPassword(password) ->
                error.setText(R.string.login_error_password)

            else -> {
                val savedId     = prefs.getString("account_id", null)
                val savedHash   = prefs.getString("password_hash", null)

                if (savedId == null || savedHash == null) {
                    saveAccount(id, password)
                } else if (
                    savedId != id ||
                    !passwordMatches(
                        savedHash,
                        prefs.getString("password_salt", "").orEmpty(),
                        password
                    )
                ) {
                    error.setText(R.string.login_error_credentials)
                    return
                } else if (
                    savedHash != passwordHash(
                        prefs.getString("password_salt", "").orEmpty(),
                        password
                    )
                ) {
                    saveAccount(id, password)
                }

                MainActivity.resetPassengerCounters(this)

                prefs.edit {
                    putBoolean(
                        MainActivity.KEY_LOGGED_IN,
                        true
                    )
                }

                error.text = ""

                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(passwordField.windowToken, 0)

                startActivity(
                    Intent(this, MainActivity::class.java)
                        .putExtra(MainActivity.EXTRA_NEW_LOGIN, true)
                )
                finish()
            }
        }
    }

    /** 비밀번호가 8자 이상이며 소문자, 대문자, 공백이 아닌 특수 문자를 포함하는지 확인 */
    private fun validPassword(value: String): Boolean =
        value.length >= 8 &&
            Regex("[a-z]").containsMatchIn(value) &&
            Regex("[A-Z]").containsMatchIn(value) &&
            value.any { !it.isLetterOrDigit() && !it.isWhitespace() }

    /** 임의의 salt와 PBKDF2 해시를 생성해 아이디 및 비밀번호 정보를 저장 */
    private fun saveAccount(id: String, password: String) {
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
            .joinToString("") { "%02x".format(it) }

        prefs.edit {
            putString("account_id", id).putString(
                "password_salt",
                salt
            )
            .putString(
                    "password_hash",
                    passwordHash(salt, password)
            )
        }
    }

    /** 입력한 비밀번호와 salt를 PBKDF2로 해시해 16진수 문자열로 반환 */
    private fun passwordHash(salt: String, password: String): String {
        val saltBytes = ByteArray(salt.length / 2) { index ->
            salt.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }

        val spec = PBEKeySpec(password.toCharArray(), saltBytes, 120_000, 256)
        val factory = runCatching { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256") }
            .getOrElse { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1") }
        return try {
            factory.generateSecret(spec).encoded.joinToString("") { "%02x".format(it) }
        } finally {
            spec.clearPassword()
        }
    }

    /** 현재 PBKDF2 해시를 먼저 비교하고 구버전 SHA-256 저장 형식도 호환 확인 */
    private fun passwordMatches(savedHash: String, salt: String, password: String): Boolean {
        val current = passwordHash(salt, password)

        if (MessageDigest.isEqual(savedHash.toByteArray(), current.toByteArray())) {
            return true
        }

        val legacy = MessageDigest.getInstance("SHA-256")
            .digest("$salt:$password".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return MessageDigest.isEqual(savedHash.toByteArray(), legacy.toByteArray())
    }
}
