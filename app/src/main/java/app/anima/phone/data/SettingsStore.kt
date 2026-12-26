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
}
