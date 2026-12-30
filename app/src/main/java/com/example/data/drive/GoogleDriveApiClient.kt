package com.example.data.drive

import com.example.data.store.DriveBackupConfig
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import java.io.File
import java.io.InputStream
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody

data class DriveBackupFile(
    val id: String,
    val name: String,
    val createdTimeMs: Long,
    val sizeBytes: Long,
    val isMonthlyArchive: Boolean = false,
)

class GoogleDriveApiException(
    message: String,
    val statusCode: Int? = null,
) : Exception(message)

@JsonClass(generateAdapter = true)
internal data class DriveUserDto(
    val emailAddress: String? = null,
    val displayName: String? = null,
)

@JsonClass(generateAdapter = true)
internal data class DriveAboutResponseDto(
    val user: DriveUserDto? = null,
)

@JsonClass(generateAdapter = true)
internal data class DriveFileDto(
    val id: String? = null,
    val name: String? = null,
    val createdTime: String? = null,
    val size: String? = null,
    val mimeType: String? = null,
    val trashed: Boolean? = null,
)

@JsonClass(generateAdapter = true)
internal data class DriveFileListDto(
    val files: List<DriveFileDto>? = null,
    val nextPageToken: String? = null,
)

@JsonClass(generateAdapter = true)
internal data class DriveFolderCreateDto(
    val name: String,
    val mimeType: String,
)

@JsonClass(generateAdapter = true)
internal data class DriveUploadMetadataDto(
    val name: String,
    val mimeType: String,
    val parents: List<String>,
)

/**
 * Lightweight Google Drive REST API v3 client over OkHttp + Moshi.
 * All requests are strictly pinned to `https://www.googleapis.com/` with validated Drive IDs
 * and streaming file upload/download so large JSON backups stay memory-safe.
 */
class GoogleDriveApiClient(
    private val okHttpClient: OkHttpClient,
    moshi: Moshi,
) {
    private val aboutAdapter = moshi.adapter(DriveAboutResponseDto::class.java)
    private val fileAdapter = moshi.adapter(DriveFileDto::class.java)
    private val fileListAdapter = moshi.adapter(DriveFileListDto::class.java)
    private val folderCreateAdapter = moshi.adapter(DriveFolderCreateDto::class.java)
    private val uploadMetaAdapter = moshi.adapter(DriveUploadMetadataDto::class.java)

    suspend fun fetchUserEmail(accessToken: String): String? = withContext(Dispatchers.IO) {
        val url = "$DRIVE_API_BASE/about?fields=user(emailAddress,displayName)"
        val body = executeForBody(
            Request.Builder()
                .url(url)
                .get()
                .header("Authorization", "Bearer $accessToken")
                .header("Accept", "application/json")
                .build(),
        )
        val parsed = runCatching { aboutAdapter.fromJson(body) }.getOrNull()
        parsed?.user?.emailAddress?.takeIf { it.isNotBlank() }
            ?: parsed?.user?.displayName?.takeIf { it.isNotBlank() }
    }

    suspend fun findOrCreateBackupFolder(
        accessToken: String,
        cachedFolderId: String?,
        folderName: String = DriveBackupConfig.BACKUP_FOLDER_NAME,
    ): String = withContext(Dispatchers.IO) {
        // 1. Verify cached folder ID still exists and is not trashed
        if (!cachedFolderId.isNullOrBlank() && VALID_DRIVE_ID_REGEX.matches(cachedFolderId)) {
            val existingOk = runCatching {
                val url = "$DRIVE_API_BASE/files/$cachedFolderId?fields=id,trashed"
                val body = executeForBody(
                    Request.Builder()
                        .url(url)
                        .get()
                        .header("Authorization", "Bearer $accessToken")
                        .build(),
                )
                val dto = fileAdapter.fromJson(body)
                dto?.id == cachedFolderId && dto.trashed != true
            }.getOrDefault(false)
            if (existingOk) return@withContext cachedFolderId
        }

        // 2. Search for an existing visible backup folder created by this app
        val escapedName = folderName.replace("\\", "\\\\").replace("'", "\\'")
        val query = "name = '$escapedName' and mimeType = '$FOLDER_MIME_TYPE' and trashed = false"
        val searchUrl = "$DRIVE_API_BASE/files?q=${urlEncode(query)}&spaces=drive&fields=files(id,name)&pageSize=10"
        val searchBody = executeForBody(
            Request.Builder()
                .url(searchUrl)
                .get()
                .header("Authorization", "Bearer $accessToken")
                .build(),
        )
        val foundId = fileListAdapter.fromJson(searchBody)?.files?.firstOrNull { !it.id.isNullOrBlank() }?.id
        if (!foundId.isNullOrBlank() && VALID_DRIVE_ID_REGEX.matches(foundId)) {
            return@withContext foundId
        }

        // 3. Create the folder
        val createJson = folderCreateAdapter.toJson(
            DriveFolderCreateDto(name = folderName, mimeType = FOLDER_MIME_TYPE),
        )
        val createBody = executeForBody(
            Request.Builder()
                .url("$DRIVE_API_BASE/files?fields=id,name")
                .post(createJson.toRequestBody(JSON_MEDIA_TYPE))
                .header("Authorization", "Bearer $accessToken")
                .build(),
        )
        val created = fileAdapter.fromJson(createBody)
        created?.id?.takeIf { VALID_DRIVE_ID_REGEX.matches(it) }
            ?: throw GoogleDriveApiException("Google Drive did not return a valid folder ID.")
    }

    suspend fun uploadJsonBackup(
        accessToken: String,
        folderId: String,
        fileName: String,
        jsonFile: File,
    ): DriveBackupFile = withContext(Dispatchers.IO) {
        validateDriveId(folderId)
        val isGzip = fileName.endsWith(".gz", ignoreCase = true)
        val contentMime = if (isGzip) "application/gzip" else "application/json"
        val contentMediaType = if (isGzip) GZIP_MEDIA_TYPE else JSON_MEDIA_TYPE
        val metaJson = uploadMetaAdapter.toJson(
            DriveUploadMetadataDto(
                name = fileName,
                mimeType = contentMime,
                parents = listOf(folderId),
            ),
        )
        val multipartBody = MultipartBody.Builder()
            .setType("multipart/related".toMediaType())
            .addPart(metaJson.toRequestBody(JSON_MEDIA_TYPE))
            .addPart(jsonFile.asRequestBody(contentMediaType))
            .build()

        val uploadUrl = "$DRIVE_UPLOAD_BASE/files?uploadType=multipart&fields=id,name,createdTime,size"
        val responseBody = executeForBody(
            Request.Builder()
                .url(uploadUrl)
                .post(multipartBody)
                .header("Authorization", "Bearer $accessToken")
                .build(),
        )
        val dto = fileAdapter.fromJson(responseBody)
            ?: throw GoogleDriveApiException("Google Drive returned an unexpected upload response.")
        dto.toBackupFile(fallbackName = fileName, fallbackSize = jsonFile.length())
    }

    suspend fun listBackupFiles(
        accessToken: String,
        folderId: String,
    ): List<DriveBackupFile> = withContext(Dispatchers.IO) {
        validateDriveId(folderId)
        val results = mutableListOf<DriveBackupFile>()
        var pageToken: String? = null
        var pages = 0

        do {
            val query = "'$folderId' in parents and trashed = false and " +
                "(mimeType = 'application/gzip' or mimeType = 'application/x-gzip' or mimeType = 'application/json')"
            val urlBuilder = StringBuilder("$DRIVE_API_BASE/files")
                .append("?q=").append(urlEncode(query))
                .append("&spaces=drive")
                .append("&orderBy=").append(urlEncode("createdTime desc"))
                .append("&fields=").append(urlEncode("nextPageToken,files(id,name,createdTime,size)"))
                .append("&pageSize=100")
            if (!pageToken.isNullOrBlank()) {
                urlBuilder.append("&pageToken=").append(urlEncode(pageToken))
            }

            val body = executeForBody(
                Request.Builder()
                    .url(urlBuilder.toString())
                    .get()
                    .header("Authorization", "Bearer $accessToken")
                    .build(),
            )
            val parsed = fileListAdapter.fromJson(body)
            parsed?.files.orEmpty().forEach { dto ->
                val id = dto.id
                if (!id.isNullOrBlank() && VALID_DRIVE_ID_REGEX.matches(id)) {
                    results.add(dto.toBackupFile())
                }
            }
            pageToken = parsed?.nextPageToken?.takeIf { it.isNotBlank() }
            pages += 1
        } while (pageToken != null && pages < MAX_LIST_PAGES)

        results.sortedByDescending { it.createdTimeMs }
    }

    suspend fun <T> downloadBackupStream(
        accessToken: String,
        fileId: String,
        consumer: suspend (InputStream) -> T,
    ): T = withContext(Dispatchers.IO) {
        validateDriveId(fileId)
        val url = "$DRIVE_API_BASE/files/$fileId?alt=media"
        validateGoogleApiUrl(url)
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer $accessToken")
            .build()

        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw mapHttpError(response.code, response.message)
            }
            val body = response.body
                ?: throw GoogleDriveApiException("Google Drive returned an empty backup file.", response.code)
            body.byteStream().use { stream -> consumer(stream) }
        }
    }

    suspend fun deleteFile(
        accessToken: String,
        fileId: String,
    ) = withContext(Dispatchers.IO) {
        validateDriveId(fileId)
        val url = "$DRIVE_API_BASE/files/$fileId"
        validateGoogleApiUrl(url)
        val request = Request.Builder()
            .url(url)
            .delete()
            .header("Authorization", "Bearer $accessToken")
            .build()
        okHttpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful && response.code != 404) {
                throw mapHttpError(response.code, response.message)
            }
        }
    }

    private fun executeForBody(request: Request): String {
        validateGoogleApiUrl(request.url.toString())
        okHttpClient.newCall(request).execute().use { response ->
            val bodyStr = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw mapHttpError(response.code, response.message)
            }
            return bodyStr
        }
    }

    private fun mapHttpError(code: Int, message: String): GoogleDriveApiException {
        return when (code) {
            401 -> GoogleDriveApiException("Google Drive session expired. Tap Connect Google Drive to re-authorize.", 401)
            403 -> GoogleDriveApiException("Google Drive access denied (403). Verify Drive permissions or storage quota.", 403)
            404 -> GoogleDriveApiException("Backup file or folder was not found on Google Drive.", 404)
            429 -> GoogleDriveApiException("Google Drive rate limit reached. Try again in a moment.", 429)
            else -> GoogleDriveApiException("Google Drive request failed (HTTP $code: $message).", code)
        }
    }

    private fun DriveFileDto.toBackupFile(
        fallbackName: String = "spotify-ranker-backup.json",
        fallbackSize: Long = 0L,
    ): DriveBackupFile {
        val safeId = id?.takeIf { VALID_DRIVE_ID_REGEX.matches(it) }
            ?: throw GoogleDriveApiException("Google Drive returned an invalid file ID.")
        return DriveBackupFile(
            id = safeId,
            name = name?.takeIf { it.isNotBlank() } ?: fallbackName,
            createdTimeMs = parseRfc3339Utc(createdTime) ?: System.currentTimeMillis(),
            sizeBytes = size?.toLongOrNull() ?: fallbackSize,
        )
    }

    private fun validateDriveId(id: String) {
        if (!VALID_DRIVE_ID_REGEX.matches(id)) {
            throw GoogleDriveApiException("Invalid Google Drive resource identifier.")
        }
    }

    private fun validateGoogleApiUrl(url: String) {
        if (!url.startsWith("https://www.googleapis.com/")) {
            throw GoogleDriveApiException("Blocked outbound request to unexpected host.")
        }
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    companion object {
        private const val DRIVE_API_BASE = "https://www.googleapis.com/drive/v3"
        private const val DRIVE_UPLOAD_BASE = "https://www.googleapis.com/upload/drive/v3"
        private const val FOLDER_MIME_TYPE = "application/vnd.google-apps.folder"
        private val JSON_MEDIA_TYPE = "application/json; charset=UTF-8".toMediaType()
        private val GZIP_MEDIA_TYPE = "application/gzip".toMediaType()
        private val VALID_DRIVE_ID_REGEX = Regex("""^[A-Za-z0-9_-]{6,128}$""")
        private const val MAX_LIST_PAGES = 10

        internal fun parseRfc3339Utc(raw: String?): Long? {
            if (raw.isNullOrBlank()) return null
            val patterns = arrayOf(
                "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
                "yyyy-MM-dd'T'HH:mm:ss'Z'",
            )
            for (pattern in patterns) {
                val parsed = runCatching {
                    SimpleDateFormat(pattern, Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }.parse(raw)?.time
                }.getOrNull()
                if (parsed != null) return parsed
            }
            return null
        }
    }
}
