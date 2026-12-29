package com.nuvio.tv.updater

import com.nuvio.tv.core.network.AppDns
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.zip.ZipFile
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ApkDownloader @Inject constructor(
    private val okHttpClient: OkHttpClient
) {

    // OkHttp does not time out the DNS lookup itself, so a resolver that stops answering would keep the
    // request — and the progress UI at 0% — stuck forever. Every lookup is capped here instead.
    private val boundedDns = BoundedDns(primary = AppDns, timeoutMs = DNS_TIMEOUT_MS)

    suspend fun download(
        url: String,
        destinationFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit
    ): Result<File> {
        return runCatching {
            destinationFile.parentFile?.mkdirs()
            val partFile = File(destinationFile.parentFile, "${destinationFile.name}.part")
            if (partFile.exists()) partFile.delete()
            if (destinationFile.exists()) destinationFile.delete()

            val request = Request.Builder()
                .url(url)
                .build()

            try {
                okHttpClient.newBuilder()
                    .dns(boundedDns)
                    // The shared 50 MB cache cannot hold a ~190 MB APK; dropping it keeps cache writes off this path.
                    .cache(null)
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(60, TimeUnit.SECONDS)
                    .writeTimeout(30, TimeUnit.SECONDS)
                    // An unbounded call could keep the download in flight — and the shared download lock held — forever;
                    // this caps the whole request, redirects included, while still allowing a slow ~190 MB fetch.
                    .callTimeout(60, TimeUnit.MINUTES)
                    .build()
                    .newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        error("Download failed: HTTP ${response.code}")
                    }

                    val body = response.body ?: error("Empty download body")
                    val total = body.contentLength().takeIf { it > 0 }
                    var downloaded = 0L

                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                if (read == 0) continue
                                output.write(buffer, 0, read)
                                downloaded += read
                                onProgress(downloaded, total)
                            }
                            output.flush()
                        }
                    }

                    if (total != null && downloaded != total) {
                        error("Incomplete download: $downloaded of $total bytes")
                    }
                }

                verifyApkArchive(partFile)
                if (!partFile.renameTo(destinationFile)) {
                    partFile.copyTo(destinationFile, overwrite = true)
                    partFile.delete()
                }
                destinationFile
            } catch (t: Throwable) {
                partFile.delete()
                destinationFile.delete()
                throw t
            }
        }
    }

    private fun verifyApkArchive(file: File) {
        if (!file.exists() || file.length() == 0L) {
            error("Downloaded APK file is empty")
        }
        ZipFile(file).use { zip ->
            if (zip.getEntry("AndroidManifest.xml") == null) {
                error("Downloaded file is not a valid APK")
            }
        }
    }

    /**
     * Resolves through [primary] (the app DoH resolver), then the system resolver, with a hard timeout on each
     * attempt, so a silent resolver can never block the download at 0% forever.
     */
    private class BoundedDns(
        private val primary: Dns,
        private val timeoutMs: Long
    ) : Dns {

        private val executor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "apk-download-dns").apply { isDaemon = true }
        }

        override fun lookup(hostname: String): List<InetAddress> =
            runCatching { lookupWithTimeout(primary, hostname) }
                .getOrElse { lookupWithTimeout(Dns.SYSTEM, hostname) }

        private fun lookupWithTimeout(dns: Dns, hostname: String): List<InetAddress> {
            val future = executor.submit(Callable { dns.lookup(hostname) })
            return try {
                future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                future.cancel(true)
                throw UnknownHostException("DNS lookup timed out for $hostname")
            } catch (e: ExecutionException) {
                throw (e.cause as? IOException) ?: UnknownHostException(hostname)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw UnknownHostException(hostname)
            }
        }
    }

    private companion object {
        const val DNS_TIMEOUT_MS = 10_000L
    }
}
