package com.caprichooms.capricore

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject

class CapriAppLauncher(context: Context) : CapriRuntime.LauncherDelegate {

    data class AppEntry(
        val label: String,
        val packageName: String,
        val normalized: String
    )

    private val appContext = context.applicationContext
    private var cachedApps: List<AppEntry> = emptyList()

    init {
        CapriRuntime.launcherDelegate = this
    }

    fun refreshCatalog(): List<AppEntry> {
        val pm = appContext.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        val seen = HashSet<String>()
        val result = mutableListOf<AppEntry>()
        for (ri in activities) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == appContext.packageName || !seen.add(pkg)) continue
            val label = ri.loadLabel(pm)?.toString()?.trim().orEmpty()
            if (label.isEmpty()) continue
            result.add(AppEntry(label, pkg, normalize(label)))
        }
        result.sortBy { it.label.lowercase() }
        cachedApps = result
        return result
    }

    override fun getAppCatalogArray(): JSONArray {
        val list = if (cachedApps.isEmpty()) refreshCatalog() else cachedApps
        val arr = JSONArray()
        for (app in list) {
            arr.put(JSONObject().apply {
                put("id", app.packageName)
                put("name", app.label)
                put("packageId", app.packageName)
                put("packageName", app.packageName)
                put("launch", true)
                put("inspect", false)
                put("text", false)
                put("allowed", true)
            })
        }
        return arr
    }

    override fun getAppCatalog(): JSONObject {
        val arr = getAppCatalogArray()
        return JSONObject().put("apps", arr).put("count", arr.length())
    }

    override fun discoverAppsArray(query: String): JSONArray {
        val list = refreshCatalog()
        val q = normalize(query)
        val filtered = if (q.isEmpty()) list else list.filter {
            it.normalized.contains(q) || it.packageName.lowercase().contains(q)
        }
        val arr = JSONArray()
        for (app in filtered.take(40)) {
            arr.put(JSONObject().apply {
                put("id", app.packageName)
                put("name", app.label)
                put("packageId", app.packageName)
                put("packageName", app.packageName)
                put("launch", true)
                put("inspect", false)
                put("text", false)
                put("allowed", true)
            })
        }
        return arr
    }

    override fun discoverApps(query: String): JSONObject =
        JSONObject().put("apps", discoverAppsArray(query))

    override fun launchByQuery(query: String): String? {
        val q = normalize(query)
        if (q.isEmpty()) return null
        val list = if (cachedApps.isEmpty()) refreshCatalog() else cachedApps

        val match = list.firstOrNull { it.normalized == q }
            ?: list.firstOrNull { it.normalized.startsWith(q) }
            ?: list.firstOrNull { it.normalized.contains(q) }
            ?: list.firstOrNull { q.contains(it.normalized) && it.normalized.length >= 3 }
            ?: list.minByOrNull { tokenScore(q, it.normalized) }?.takeIf { tokenScore(q, it.normalized) <= 3 }
            ?: return null

        val launchIntent = appContext.packageManager.getLaunchIntentForPackage(match.packageName) ?: return null
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            appContext.startActivity(launchIntent)
            match.label
        } catch (_: Throwable) {
            null
        }
    }

    private fun normalize(s: String): String =
        s.lowercase().replace(Regex("[^a-z0-9а-яё]+"), "")

    private fun tokenScore(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 999
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = i - 1
            dp[0] = i
            for (j in 1..b.length) {
                val cur = dp[j]
                dp[j] = if (a[i - 1] == b[j - 1]) prev else 1 + minOf(prev, dp[j], dp[j - 1])
                prev = cur
            }
        }
        return dp[b.length]
    }
}
