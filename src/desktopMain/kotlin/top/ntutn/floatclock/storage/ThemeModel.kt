package top.ntutn.floatclock.storage
import top.ntutn.floatclock.DEFAULT_BACKGROUND
import androidx.datastore.core.okio.OkioSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.BufferedSink
import okio.BufferedSource

@Serializable
data class SavedWindowPosition(
    val x: Int,
    val y: Int,
    val displayId: String? = null,
)

@Serializable
data class ThemeModel(
    val theme: String,
    val colorR: Int,
    val colorG: Int,
    val colorB: Int,
    val showNetSpeed: Boolean = false,
    val backgroundColor: String = DEFAULT_BACKGROUND,
    val showOutline: Boolean = false,
    val outlineColor: String = "white",
    val windowPositions: Map<String, SavedWindowPosition> = emptyMap(),
) {
    object Serializer: OkioSerializer<ThemeModel> {
        private val jsonClient = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true  // 自动转换无效值为默认值
            explicitNulls = false     // 不序列化null值字段
        }

        override val defaultValue: ThemeModel = ThemeModel("digital", 0x1A, 0x3B, 0x32, false)

        override suspend fun readFrom(source: BufferedSource): ThemeModel {
            return jsonClient.decodeFromString(source.readUtf8())
        }

        override suspend fun writeTo(
            t: ThemeModel,
            sink: BufferedSink
        ) {
            sink.use {
                it.writeUtf8(jsonClient.encodeToString(t))
            }
        }
    }
}
