package app.schoolflow.auth

/**
 * Abstraction supplying the SchoolFlow backend base URL without exposing private
 * production/development infrastructure addresses in the open-source auth module.
 */
interface BackendAuthConfig {
    suspend fun baseUrl(): String
    val allowInsecureHttpInDev: Boolean
}

/**
 * Abstraction over non-secret profile metadata persisted separately from
 * Android Keystore tokens. Raw access/refresh tokens are NEVER written here.
 */
interface SessionMetadataStore {
    suspend fun persistProfileMetadata(profile: CloudAccountProfile)
    suspend fun clearProfileMetadata()
}
