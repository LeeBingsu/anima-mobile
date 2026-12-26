package app.anima.phone.data

import android.content.Context
import androidx.core.content.edit

/** 그림마다 달라지지 않는 설정. 그림의 입력값은 [DraftStore]에 있다 */
class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** `${이름}`을 찾을 와카아카 유저 아이디. 안 넣었으면 "" */
    var wakaakaUser: String
        get() = prefs.getString("wakaakaUser", "")!!
        set(value) = prefs.edit { putString("wakaakaUser", value) }

    /** 그림이 완성될 때마다 갤러리에도 저장한다 */
    var autoSave: Boolean
        get() = prefs.getBoolean("autoSave", false)
        set(value) = prefs.edit { putBoolean("autoSave", value) }

    /** 치는 동안 태그 후보를 보여 준다. ${와 __ 뒤의 와일드카드 이름은 이것과 상관없이 나온다 */
    var suggestTags: Boolean
        get() = prefs.getBoolean("suggestTags", true)
        set(value) = prefs.edit { putBoolean("suggestTags", value) }

    /** 화면을 마지막으로 떠난 때. 처음에는 지금이라, 전에 만든 결과는 본 것으로 친다 */
    var seenAt: Long
        get() = prefs.getLong("seenAt", System.currentTimeMillis())
        set(value) = prefs.edit { putLong("seenAt", value) }

    /** 이때까지 만든 결과는 만들기 화면에 보이지 않는다(이전 결과에는 있다) */
    var hideBefore: Long
        get() = prefs.getLong("hideBefore", 0)
        set(value) = prefs.edit { putLong("hideBefore", value) }

    /** 앱 밖으로 내보내는 png에 프롬프트와 설정을 적는다. 받은 사람도 읽을 수 있어 처음에는 꺼 둔다 */
    var embed: Boolean
        get() = prefs.getBoolean("embed", false)
        set(value) = prefs.edit { putBoolean("embed", value) }

    /** 같은 글로 지금까지 만든 장수. {@…}와 {!…}가 몇 번째 것을 고를지 정한다. 글이 바뀌면 처음부터 센다 */
    fun turnOf(text: String): Long = if (prefs.getInt("turnText", 0) == text.hashCode()) prefs.getLong("turn", 0) else 0

    fun advance(text: String, count: Int) = turnOf(text).let { now ->
        prefs.edit { putInt("turnText", text.hashCode()).putLong("turn", now + count) }
    }
}
