package net.fibravip.equipetatico

import android.content.Context
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.Normalizer
import java.util.regex.Pattern

data class PortalItem(
    val id: String,
    @StringRes val titleRes: Int,
    @StringRes val descRes: Int,
    @StringRes val badgeRes: Int?,
    @DrawableRes val iconRes: Int,
    @ColorRes val iconTintRes: Int,
    @ColorRes val iconBgRes: Int,
    @ColorRes val badgeBgRes: Int = R.color.fibra_red_soft,
    @ColorRes val badgeTextRes: Int = R.color.fibra_red_dark,
    val url: String
)

object PortalCatalog {

    const val WEB_PORTAL_URL = "https://fibravip.net/funcionarios/"

    private const val PREFS_NAME = "equipe_tatico_links"
    private const val KEY_INSPECAO_URL = "url_inspecao_veicular"
    private const val KEY_ENTRADA_SAIDA_URL = "url_entrada_saida_veiculos"

    private const val DEFAULT_INSPECAO_URL =
        "https://docs.google.com/forms/d/e/1FAIpQLSfMPIEu6ghwnUPGWJDrr7F5sioL3Qhy4HTLoOOzv8p4olm7Iw/viewform"
    private const val DEFAULT_ENTRADA_SAIDA_URL =
        "https://docs.google.com/forms/d/e/1FAIpQLSeyPT4uxg3xuxWHfTaSMdOI_xc-o6XOI3rrGJfsrrr-xgaaCw/viewform"

    private val ANCHOR_PATTERN = Pattern.compile(
        "<a\\b[^>]*href=[\"']([^\"']+)[\"'][^>]*>(.*?)</a>",
        Pattern.CASE_INSENSITIVE or Pattern.DOTALL
    )
    private val TAG_PATTERN = Pattern.compile("<[^>]+>")

    fun getVehicleItems(context: Context): List<PortalItem> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val inspecaoUrl = prefs.getString(KEY_INSPECAO_URL, DEFAULT_INSPECAO_URL) ?: DEFAULT_INSPECAO_URL
        val entradaSaidaUrl = prefs.getString(KEY_ENTRADA_SAIDA_URL, DEFAULT_ENTRADA_SAIDA_URL) ?: DEFAULT_ENTRADA_SAIDA_URL

        return listOf(
            PortalItem(
                id = "inspecao_veicular",
                titleRes = R.string.item_vehicle_inspection_title,
                descRes = R.string.item_vehicle_inspection_desc,
                badgeRes = R.string.badge_daily,
                iconRes = R.drawable.ic_vehicle_check,
                iconTintRes = R.color.fibra_red,
                iconBgRes = R.color.fibra_red_soft,
                badgeBgRes = R.color.fibra_red_soft,
                badgeTextRes = R.color.fibra_red_dark,
                url = inspecaoUrl
            ),
            PortalItem(
                id = "entrada_saida_veiculos",
                titleRes = R.string.item_vehicle_flow_title,
                descRes = R.string.item_vehicle_flow_desc,
                badgeRes = R.string.badge_daily,
                iconRes = R.drawable.ic_vehicle_flow,
                iconTintRes = R.color.fibra_blue_text,
                iconBgRes = R.color.fibra_blue_soft,
                badgeBgRes = R.color.fibra_blue_soft,
                badgeTextRes = R.color.fibra_blue_text,
                url = entradaSaidaUrl
            )
        )
    }

    /**
     * Fetches https://fibravip.net/funcionarios/ and refreshes cached Google Form URLs
     * for Inspeção Veicular and Entrada e Saída de Veículos whenever they change on the site.
     */
    fun syncFromWebsite(context: Context): Boolean {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(WEB_PORTAL_URL)
            connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 6000
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "EquipeTaticoAndroid/1.1")
            }
            if (connection.responseCode !in 200..299) {
                return false
            }

            val html = BufferedReader(InputStreamReader(connection.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }

            var newInspecaoUrl: String? = null
            var newEntradaSaidaUrl: String? = null

            val matcher = ANCHOR_PATTERN.matcher(html)
            while (matcher.find()) {
                val href = matcher.group(1)?.trim() ?: continue
                if (!href.startsWith("https://") && !href.startsWith("http://")) continue
                val rawText = TAG_PATTERN.matcher(matcher.group(2) ?: "").replaceAll(" ")
                val normalized = normalizeText(rawText)

                if (normalized.contains("inspecao") && normalized.contains("veicular")) {
                    newInspecaoUrl = href
                } else if (normalized.contains("entrada") && normalized.contains("saida") && normalized.contains("veiculo")) {
                    newEntradaSaidaUrl = href
                }
            }

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().apply {
                if (!newInspecaoUrl.isNullOrBlank()) putString(KEY_INSPECAO_URL, newInspecaoUrl)
                if (!newEntradaSaidaUrl.isNullOrBlank()) putString(KEY_ENTRADA_SAIDA_URL, newEntradaSaidaUrl)
            }.apply()

            true
        } catch (_: Exception) {
            false
        } finally {
            connection?.disconnect()
        }
    }

    private fun normalizeText(input: String): String {
        val decomposed = Normalizer.normalize(input, Normalizer.Form.NFD)
        return decomposed.replace("\\p{InCombiningDiacriticalMarks}+".toRegex(), "")
            .lowercase()
            .replace("\\s+".toRegex(), " ")
            .trim()
    }
}
