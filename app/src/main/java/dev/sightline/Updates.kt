package dev.sightline

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

private fun request(url: String) = (URL(url).openConnection() as HttpsURLConnection).apply {
    connectTimeout = 8000
    readTimeout = 30000
    setRequestProperty("User-Agent","SightLine-Android")
}

@Suppress("DEPRECATION")
fun fetchUpdate(context: Context): Intent? {
    val repo = BuildConfig.REPO
    val api = request("https://api.github.com/repos/$repo/releases/latest")
    val release = try {
        if (api.responseCode == 404) return null
        JSONObject(api.inputStream.bufferedReader().use { it.readText() })
    } finally { api.disconnect() }
    val assets = release.getJSONArray("assets")
    val asset = (0 until assets.length()).map { assets.getJSONObject(it) }
        .firstOrNull { it.getString("name").matches(Regex("SightLine-[0-9]+[.]apk")) } ?: return null
    val name = asset.getString("name")
    val code = name.substringAfter("-").substringBefore(".").toInt()
    if (code <= BuildConfig.VERSION_CODE) return null
    val url = asset.getString("browser_download_url")
    require(url.startsWith("https://github.com/$repo/releases/download/"))
    val file = File(context.cacheDir,"updates/$name")
    file.parentFile!!.mkdirs()
    if (!file.exists()) {
        val temp = File(file.parentFile,"pending-$name")
        val connection = request(url)
        try {
            connection.inputStream.use { source -> temp.outputStream().use { source.copyTo(it) } }
            val hash = MessageDigest.getInstance("SHA-256")
            temp.inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    hash.update(buffer,0,count)
                }
            }
            require("sha256:" + hash.digest().joinToString("") { "%02x".format(it) } == asset.getString("digest"))
            val pm = context.packageManager
            val apk = requireNotNull(pm.getPackageArchiveInfo(temp.path,PackageManager.GET_SIGNATURES))
            val installed = pm.getPackageInfo(context.packageName,PackageManager.GET_SIGNATURES)
            require(apk.packageName == context.packageName && apk.versionCode == code)
            require(!installed.signatures.isNullOrEmpty() && installed.signatures.contentEquals(apk.signatures))
            check(temp.renameTo(file))
        } finally { connection.disconnect(); temp.delete() }
    }
    return Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(FileProvider.getUriForFile(context,"dev.sightline.files",file),"application/vnd.android.package-archive")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

