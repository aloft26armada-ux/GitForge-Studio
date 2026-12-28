package com.termux.app.apkbuilder;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Persistent SQLite database implementing all 8 Hybrid Android APK Builder entities:
 * PROJECT, BUILD_JOB, BUILD_REQUIREMENT, GLOBAL_CACHE_RESOURCE, CACHE_USAGE,
 * DOWNLOAD_JOB, BUILD_ARTIFACT, and SIGNING_CONFIG.
 */
public final class ApkBuilderDatabaseHelper extends SQLiteOpenHelper {

    public static final String DB_NAME = "hybrid_apk_builder_v1.db";
    private static final int DB_VERSION = 4;
    public static final String DEFAULT_OWNER_ID = "local_developer";

    private static volatile ApkBuilderDatabaseHelper sInstance;

    public static ApkBuilderDatabaseHelper getInstance(@NonNull Context context) {
        if (sInstance == null) {
            synchronized (ApkBuilderDatabaseHelper.class) {
                if (sInstance == null) {
                    sInstance = new ApkBuilderDatabaseHelper(context.getApplicationContext(), DB_NAME);
                }
            }
        }
        return sInstance;
    }

    public ApkBuilderDatabaseHelper(@NonNull Context context, @Nullable String dbName) {
        super(context, dbName, null, DB_VERSION);
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.setForeignKeyConstraintsEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS PROJECT (" +
            "id TEXT PRIMARY KEY, owner_id TEXT NOT NULL, name TEXT NOT NULL, " +
            "package_name TEXT NOT NULL, framework TEXT NOT NULL, language TEXT NOT NULL, " +
            "source_location TEXT NOT NULL, configuration TEXT NOT NULL, " +
            "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS BUILD_JOB (" +
            "id TEXT PRIMARY KEY, project_id TEXT NOT NULL, owner_id TEXT NOT NULL, " +
            "status TEXT NOT NULL, build_type TEXT NOT NULL, output_format TEXT NOT NULL, " +
            "requirements_manifest_id TEXT, manifest_json TEXT, " +
            "resource_preparation_status TEXT NOT NULL, " +
            "cache_hit_count INTEGER NOT NULL DEFAULT 0, " +
            "cache_miss_count INTEGER NOT NULL DEFAULT 0, " +
            "offline_mode INTEGER NOT NULL DEFAULT 0, " +
            "started_at INTEGER NOT NULL, completed_at INTEGER DEFAULT 0, " +
            "error_summary TEXT, log_path TEXT)");

        db.execSQL("CREATE TABLE IF NOT EXISTS BUILD_REQUIREMENT (" +
            "id TEXT PRIMARY KEY, build_job_id TEXT NOT NULL, resource_type TEXT NOT NULL, " +
            "resource_name TEXT NOT NULL, required_version TEXT NOT NULL, compatibility TEXT NOT NULL, " +
            "resource_status TEXT NOT NULL, cache_resource_id TEXT, details TEXT)");

        db.execSQL("CREATE TABLE IF NOT EXISTS GLOBAL_CACHE_RESOURCE (" +
            "id TEXT PRIMARY KEY, resource_type TEXT NOT NULL, resource_name TEXT NOT NULL, " +
            "version TEXT NOT NULL, platform TEXT NOT NULL, architecture TEXT NOT NULL, " +
            "distribution_id TEXT NOT NULL, checksum TEXT NOT NULL, source_repository TEXT NOT NULL, " +
            "storage_location TEXT NOT NULL, size_bytes INTEGER NOT NULL DEFAULT 0, " +
            "verification_status TEXT NOT NULL, installation_status TEXT NOT NULL, " +
            "compatibility_metadata TEXT, pinned INTEGER NOT NULL DEFAULT 0, " +
            "usage_count INTEGER NOT NULL DEFAULT 0, last_used_at INTEGER NOT NULL, " +
            "created_at INTEGER NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS CACHE_USAGE (" +
            "id TEXT PRIMARY KEY, cache_resource_id TEXT NOT NULL, build_job_id TEXT NOT NULL, " +
            "project_id TEXT NOT NULL, usage_timestamp INTEGER NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS DOWNLOAD_JOB (" +
            "id TEXT PRIMARY KEY, resource_id TEXT NOT NULL, resource_name TEXT NOT NULL, " +
            "resource_type TEXT NOT NULL, version TEXT NOT NULL, status TEXT NOT NULL, " +
            "source TEXT NOT NULL, bytes_downloaded INTEGER NOT NULL DEFAULT 0, " +
            "total_bytes INTEGER NOT NULL DEFAULT 0, checksum_status TEXT NOT NULL, " +
            "retry_count INTEGER NOT NULL DEFAULT 0, error_message TEXT, " +
            "started_at INTEGER NOT NULL, completed_at INTEGER DEFAULT 0)");

        db.execSQL("CREATE TABLE IF NOT EXISTS BUILD_ARTIFACT (" +
            "id TEXT PRIMARY KEY, build_job_id TEXT NOT NULL, project_id TEXT NOT NULL, " +
            "owner_id TEXT NOT NULL, artifact_type TEXT NOT NULL, storage_location TEXT NOT NULL, " +
            "file_size INTEGER NOT NULL DEFAULT 0, sha256 TEXT NOT NULL, " +
            "verification_status TEXT NOT NULL, metadata_json TEXT, created_at INTEGER NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS SIGNING_CONFIG (" +
            "id TEXT PRIMARY KEY, owner_id TEXT NOT NULL, project_id TEXT NOT NULL, " +
            "secure_keystore_reference TEXT NOT NULL, key_alias TEXT NOT NULL, " +
            "subject_dn TEXT, sha256_fingerprint TEXT, created_at INTEGER NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS GITHUB_CONFIG (" +
            "owner_id TEXT PRIMARY KEY, " +
            "connected INTEGER NOT NULL DEFAULT 0, " +
            "github_username TEXT NOT NULL DEFAULT '', " +
            "token_encrypted TEXT NOT NULL DEFAULT '', " +
            "token_iv TEXT NOT NULL DEFAULT '', " +
            "token_masked TEXT NOT NULL DEFAULT '', " +
            "repo_owner TEXT NOT NULL DEFAULT '', " +
            "repo_name TEXT NOT NULL DEFAULT '', " +
            "repo_url TEXT NOT NULL DEFAULT '', " +
            "branch TEXT NOT NULL DEFAULT 'main', " +
            "default_commit_message TEXT NOT NULL DEFAULT 'Update project files from GitForge Studio', " +
            "author_name TEXT NOT NULL DEFAULT '', " +
            "author_email TEXT NOT NULL DEFAULT '', " +
            "last_tested_at INTEGER NOT NULL DEFAULT 0, " +
            "last_test_status TEXT NOT NULL DEFAULT '', " +
            "updated_at INTEGER NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS AI_CONFIG (" +
            "owner_id TEXT PRIMARY KEY, " +
            "connected INTEGER NOT NULL DEFAULT 0, " +
            "provider TEXT NOT NULL DEFAULT 'auto', " +
            "base_url TEXT NOT NULL DEFAULT '', " +
            "api_key_encrypted TEXT NOT NULL DEFAULT '', " +
            "api_key_iv TEXT NOT NULL DEFAULT '', " +
            "api_key_masked TEXT NOT NULL DEFAULT '', " +
            "model_id TEXT NOT NULL DEFAULT '', " +
            "cached_models_json TEXT NOT NULL DEFAULT '[]', " +
            "last_tested_at INTEGER NOT NULL DEFAULT 0, " +
            "last_test_status TEXT NOT NULL DEFAULT '', " +
            "updated_at INTEGER NOT NULL)");

        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cache_lookup ON GLOBAL_CACHE_RESOURCE(resource_type, version, platform, architecture)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_build_project ON BUILD_JOB(project_id, started_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_req_job ON BUILD_REQUIREMENT(build_job_id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_usage_res ON CACHE_USAGE(cache_resource_id)");
        db.execSQL("CREATE TABLE IF NOT EXISTS AGENT_SESSION (" +
            "session_id TEXT PRIMARY KEY, " +
            "owner_id TEXT NOT NULL, " +
            "project_id TEXT NOT NULL DEFAULT '', " +
            "title TEXT NOT NULL DEFAULT 'New AI Session', " +
            "status TEXT NOT NULL DEFAULT 'IDLE', " +
            "auto_approve INTEGER NOT NULL DEFAULT 0, " +
            "timeline_json TEXT NOT NULL DEFAULT '[]', " +
            "llm_history_json TEXT NOT NULL DEFAULT '[]', " +
            "total_steps INTEGER NOT NULL DEFAULT 0, " +
            "total_tool_calls INTEGER NOT NULL DEFAULT 0, " +
            "total_input_tokens INTEGER NOT NULL DEFAULT 0, " +
            "total_output_tokens INTEGER NOT NULL DEFAULT 0, " +
            "max_steps_per_turn INTEGER NOT NULL DEFAULT 12, " +
            "max_tokens_per_turn INTEGER NOT NULL DEFAULT 60000, " +
            "created_at INTEGER NOT NULL, " +
            "updated_at INTEGER NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS AGENT_AUDIT_LOG (" +
            "id TEXT PRIMARY KEY, " +
            "session_id TEXT NOT NULL, " +
            "owner_id TEXT NOT NULL, " +
            "project_id TEXT NOT NULL DEFAULT '', " +
            "step INTEGER NOT NULL DEFAULT 0, " +
            "tool_name TEXT NOT NULL, " +
            "args_summary TEXT NOT NULL DEFAULT '', " +
            "status TEXT NOT NULL, " +
            "mutated INTEGER NOT NULL DEFAULT 0, " +
            "exit_code INTEGER, " +
            "duration_ms INTEGER NOT NULL DEFAULT 0, " +
            "output_snippet TEXT NOT NULL DEFAULT '', " +
            "created_at INTEGER NOT NULL)");

        db.execSQL("CREATE TABLE IF NOT EXISTS AGENT_CHECKPOINT (" +
            "batch_id TEXT PRIMARY KEY, " +
            "session_id TEXT NOT NULL, " +
            "owner_id TEXT NOT NULL, " +
            "project_id TEXT NOT NULL, " +
            "originals_json TEXT NOT NULL, " +
            "created_at INTEGER NOT NULL)");

        db.execSQL("CREATE INDEX IF NOT EXISTS idx_artifact_project ON BUILD_ARTIFACT(project_id, created_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_agent_session_owner ON AGENT_SESSION(owner_id, project_id, updated_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_agent_audit_session ON AGENT_AUDIT_LOG(owner_id, session_id, created_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_agent_cp_session ON AGENT_CHECKPOINT(session_id, owner_id)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        migrateSchema(db, oldVersion, newVersion);
    }

    /**
     * Structured, idempotent schema migration pipeline supporting incremental column additions
     * on existing tables as well as creating newly introduced tables/indexes.
     */
    public void migrateSchema(@NonNull SQLiteDatabase db, int oldVersion, int newVersion) {
        onCreate(db);
        if (oldVersion < 4) {
            addColumnIfMissing(db, "GITHUB_CONFIG", "default_commit_message",
                "TEXT NOT NULL DEFAULT 'Update project files from GitForge Studio'");
            addColumnIfMissing(db, "AGENT_SESSION", "max_steps_per_turn", "INTEGER NOT NULL DEFAULT 12");
            addColumnIfMissing(db, "AGENT_SESSION", "max_tokens_per_turn", "INTEGER NOT NULL DEFAULT 60000");
        }
    }

    public static boolean hasColumn(@NonNull SQLiteDatabase db, @NonNull String tableName, @NonNull String columnName) {
        if (!tableName.matches("^[A-Za-z0-9_]+$")) return false;
        try (Cursor c = db.rawQuery("PRAGMA table_info(" + tableName + ")", null)) {
            if (c == null) return false;
            int nameIdx = c.getColumnIndex("name");
            if (nameIdx < 0) return false;
            while (c.moveToNext()) {
                if (columnName.equalsIgnoreCase(c.getString(nameIdx))) {
                    return true;
                }
            }
        } catch (Throwable t) {
            ApkBuilderUtils.logWarn("ApkBuilderDB", "PRAGMA table_info failed for " + tableName, t);
        }
        return false;
    }

    public static boolean addColumnIfMissing(@NonNull SQLiteDatabase db, @NonNull String tableName,
                                             @NonNull String columnName, @NonNull String columnDef) {
        if (!tableName.matches("^[A-Za-z0-9_]+$") || !columnName.matches("^[A-Za-z0-9_]+$")) {
            return false;
        }
        if (hasColumn(db, tableName, columnName)) {
            return false;
        }
        db.execSQL("ALTER TABLE " + tableName + " ADD COLUMN " + columnName + " " + columnDef);
        return true;
    }

    public void upsertProject(@NonNull JSONObject project) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        long now = System.currentTimeMillis();
        cv.put("id", project.optString("id"));
        cv.put("owner_id", project.optString("owner_id", DEFAULT_OWNER_ID));
        cv.put("name", project.optString("name", "Untitled App"));
        cv.put("package_name", project.optString("package_name", "com.example.app"));
        cv.put("framework", project.optString("framework", "native_android"));
        cv.put("language", project.optString("language", "kotlin"));
        cv.put("source_location", project.optString("source_location", ""));
        JSONObject cfg = project.optJSONObject("configuration");
        cv.put("configuration", cfg != null ? cfg.toString() : project.optString("configuration", "{}"));
        cv.put("created_at", project.optLong("created_at", now));
        cv.put("updated_at", project.optLong("updated_at", now));
        db.insertWithOnConflict("PROJECT", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        checkpointQuietly(db);
    }

    @Nullable
    public JSONObject getProject(@NonNull String projectId, @NonNull String ownerId) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("PROJECT", null, "id=? AND owner_id=?",
                new String[]{projectId, ownerId}, null, null, null)) {
            if (c.moveToFirst()) return projectFromCursor(c);
        }
        return null;
    }

    @NonNull
    public List<JSONObject> listProjects(@NonNull String ownerId) {
        List<JSONObject> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("PROJECT", null, "owner_id=?",
                new String[]{ownerId}, null, null, "updated_at DESC")) {
            while (c.moveToNext()) out.add(projectFromCursor(c));
        }
        return out;
    }

    public boolean deleteProject(@NonNull String projectId, @NonNull String ownerId) {
        SQLiteDatabase db = getWritableDatabase();
        // Preserve user release signing keystores (SIGNING_CONFIG) across project deletions/re-imports;
        // keystores are only removed when explicitly deleted in Keystores and Signing.
        boolean deleted;
        db.beginTransaction();
        try {
            String[] projOwnerArgs = new String[]{projectId, ownerId};
            db.delete("BUILD_REQUIREMENT",
                "build_job_id IN (SELECT id FROM BUILD_JOB WHERE project_id=? AND owner_id=?)",
                projOwnerArgs);
            db.delete("CACHE_USAGE",
                "project_id=? AND build_job_id IN (SELECT id FROM BUILD_JOB WHERE project_id=? AND owner_id=?)",
                new String[]{projectId, projectId, ownerId});
            db.delete("BUILD_ARTIFACT", "project_id=? AND owner_id=?", projOwnerArgs);
            db.delete("BUILD_JOB", "project_id=? AND owner_id=?", projOwnerArgs);
            db.delete("AGENT_AUDIT_LOG",
                "(project_id=? AND owner_id=?) OR session_id IN (SELECT session_id FROM AGENT_SESSION WHERE project_id=? AND owner_id=?)",
                new String[]{projectId, ownerId, projectId, ownerId});
            db.delete("AGENT_CHECKPOINT",
                "(project_id=? AND owner_id=?) OR session_id IN (SELECT session_id FROM AGENT_SESSION WHERE project_id=? AND owner_id=?)",
                new String[]{projectId, ownerId, projectId, ownerId});
            db.delete("AGENT_SESSION", "project_id=? AND owner_id=?", projOwnerArgs);
            deleted = db.delete("PROJECT", "id=? AND owner_id=?", projOwnerArgs) > 0;
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        if (deleted) checkpointQuietly(db);
        return deleted;
    }

    @NonNull
    private static JSONObject projectFromCursor(@NonNull Cursor c) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("id", c.getString(c.getColumnIndexOrThrow("id")));
            obj.put("owner_id", c.getString(c.getColumnIndexOrThrow("owner_id")));
            obj.put("name", c.getString(c.getColumnIndexOrThrow("name")));
            obj.put("package_name", c.getString(c.getColumnIndexOrThrow("package_name")));
            obj.put("framework", c.getString(c.getColumnIndexOrThrow("framework")));
            obj.put("language", c.getString(c.getColumnIndexOrThrow("language")));
            obj.put("source_location", c.getString(c.getColumnIndexOrThrow("source_location")));
            String cfgRaw = c.getString(c.getColumnIndexOrThrow("configuration"));
            try {
                obj.put("configuration", new JSONObject(cfgRaw != null ? cfgRaw : "{}"));
            } catch (Exception e) {
                obj.put("configuration", new JSONObject());
            }
            obj.put("created_at", c.getLong(c.getColumnIndexOrThrow("created_at")));
            obj.put("updated_at", c.getLong(c.getColumnIndexOrThrow("updated_at")));
        } catch (Exception ignored) {
        }
        return obj;
    }

    public void createBuildJob(@NonNull String id, @NonNull String projectId, @NonNull String ownerId,
                               @NonNull String buildType, @NonNull String outputFormat, @NonNull String logPath) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("id", id);
        cv.put("project_id", projectId);
        cv.put("owner_id", ownerId);
        cv.put("status", BuildPipelineState.CREATED.name());
        cv.put("build_type", buildType);
        cv.put("output_format", outputFormat);
        cv.put("resource_preparation_status", "PENDING");
        cv.put("cache_hit_count", 0);
        cv.put("cache_miss_count", 0);
        cv.put("offline_mode", 0);
        cv.put("started_at", System.currentTimeMillis());
        cv.put("completed_at", 0L);
        cv.put("error_summary", "");
        cv.put("log_path", logPath);
        db.insertWithOnConflict("BUILD_JOB", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public void updateBuildJobState(@NonNull String buildJobId, @NonNull BuildPipelineState state,
                                    @Nullable String prepStatus, @Nullable String errorSummary) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("status", state.name());
        if (prepStatus != null) cv.put("resource_preparation_status", prepStatus);
        if (errorSummary != null) cv.put("error_summary", errorSummary);
        if (state.isTerminal()) cv.put("completed_at", System.currentTimeMillis());
        db.update("BUILD_JOB", cv, "id=?", new String[]{buildJobId});
    }

    public void updateBuildJobManifest(@NonNull String buildJobId, @NonNull String manifestId,
                                       @NonNull String manifestJson, int cacheHits, int cacheMisses, boolean offlineMode) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("requirements_manifest_id", manifestId);
        cv.put("manifest_json", manifestJson);
        cv.put("cache_hit_count", cacheHits);
        cv.put("cache_miss_count", cacheMisses);
        cv.put("offline_mode", offlineMode ? 1 : 0);
        db.update("BUILD_JOB", cv, "id=?", new String[]{buildJobId});
    }

    public void replaceBuildRequirements(@NonNull String buildJobId, @NonNull List<JSONObject> reqs) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("BUILD_REQUIREMENT", "build_job_id=?", new String[]{buildJobId});
            for (JSONObject r : reqs) {
                ContentValues cv = new ContentValues();
                cv.put("id", r.optString("id"));
                cv.put("build_job_id", buildJobId);
                cv.put("resource_type", r.optString("resource_type"));
                cv.put("resource_name", r.optString("resource_name"));
                cv.put("required_version", r.optString("required_version"));
                cv.put("compatibility", r.optString("compatibility", "EXACT"));
                cv.put("resource_status", r.optString("resource_status", "PENDING"));
                cv.put("cache_resource_id", r.optString("cache_resource_id", ""));
                cv.put("details", r.optString("details", ""));
                db.insertWithOnConflict("BUILD_REQUIREMENT", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public void updateBuildRequirementStatus(@NonNull String reqId, @NonNull String status,
                                             @Nullable String cacheResourceId, @Nullable String details) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("resource_status", status);
        if (cacheResourceId != null) cv.put("cache_resource_id", cacheResourceId);
        if (details != null) cv.put("details", details);
        db.update("BUILD_REQUIREMENT", cv, "id=?", new String[]{reqId});
    }

    @Nullable
    public JSONObject getBuildJob(@NonNull String buildJobId) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("BUILD_JOB", null, "id=?", new String[]{buildJobId}, null, null, null)) {
            if (c.moveToFirst()) return buildJobFromCursor(c, true);
        }
        return null;
    }

    @NonNull
    public List<JSONObject> listBuildJobs(@Nullable String projectId, @NonNull String ownerId, int limit) {
        List<JSONObject> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        String where = projectId != null && !projectId.isEmpty() ? "project_id=? AND owner_id=?" : "owner_id=?";
        String[] args = projectId != null && !projectId.isEmpty() ? new String[]{projectId, ownerId} : new String[]{ownerId};
        try (Cursor c = db.query("BUILD_JOB", null, where, args, null, null, "started_at DESC", String.valueOf(limit))) {
            while (c.moveToNext()) out.add(buildJobFromCursor(c, false));
        }
        return out;
    }

    public boolean deleteBuildJob(@NonNull String buildJobId, @NonNull String ownerId) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            int removed = db.delete("BUILD_JOB", "id=? AND owner_id=?", new String[]{buildJobId, ownerId});
            if (removed > 0) {
                db.delete("BUILD_REQUIREMENT", "build_job_id=?", new String[]{buildJobId});
                db.delete("CACHE_USAGE", "build_job_id=?", new String[]{buildJobId});
                db.delete("BUILD_ARTIFACT", "build_job_id=? AND owner_id=?", new String[]{buildJobId, ownerId});
            }
            db.setTransactionSuccessful();
            return removed > 0;
        } finally {
            db.endTransaction();
        }
    }

    @NonNull
    public List<JSONObject> listBuildRequirements(@NonNull String buildJobId) {
        List<JSONObject> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("BUILD_REQUIREMENT", null, "build_job_id=?", new String[]{buildJobId}, null, null, null)) {
            while (c.moveToNext()) {
                JSONObject r = new JSONObject();
                try {
                    r.put("id", c.getString(c.getColumnIndexOrThrow("id")));
                    r.put("build_job_id", c.getString(c.getColumnIndexOrThrow("build_job_id")));
                    r.put("resource_type", c.getString(c.getColumnIndexOrThrow("resource_type")));
                    r.put("resource_name", c.getString(c.getColumnIndexOrThrow("resource_name")));
                    r.put("required_version", c.getString(c.getColumnIndexOrThrow("required_version")));
                    r.put("compatibility", c.getString(c.getColumnIndexOrThrow("compatibility")));
                    r.put("resource_status", c.getString(c.getColumnIndexOrThrow("resource_status")));
                    r.put("cache_resource_id", c.getString(c.getColumnIndexOrThrow("cache_resource_id")));
                    r.put("details", c.getString(c.getColumnIndexOrThrow("details")));
                } catch (Exception ignored) {
                }
                out.add(r);
            }
        }
        return out;
    }

    @NonNull
    private JSONObject buildJobFromCursor(@NonNull Cursor c, boolean includeRequirements) {
        JSONObject obj = new JSONObject();
        try {
            String id = c.getString(c.getColumnIndexOrThrow("id"));
            obj.put("id", id);
            obj.put("project_id", c.getString(c.getColumnIndexOrThrow("project_id")));
            obj.put("owner_id", c.getString(c.getColumnIndexOrThrow("owner_id")));
            obj.put("status", c.getString(c.getColumnIndexOrThrow("status")));
            obj.put("build_type", c.getString(c.getColumnIndexOrThrow("build_type")));
            obj.put("output_format", c.getString(c.getColumnIndexOrThrow("output_format")));
            obj.put("requirements_manifest_id", c.getString(c.getColumnIndexOrThrow("requirements_manifest_id")));
            String mJson = c.getString(c.getColumnIndexOrThrow("manifest_json"));
            if (mJson != null && !mJson.isEmpty()) {
                try {
                    obj.put("manifest", new JSONObject(mJson));
                } catch (Exception ignored) {
                }
            }
            obj.put("resource_preparation_status", c.getString(c.getColumnIndexOrThrow("resource_preparation_status")));
            obj.put("cache_hit_count", c.getInt(c.getColumnIndexOrThrow("cache_hit_count")));
            obj.put("cache_miss_count", c.getInt(c.getColumnIndexOrThrow("cache_miss_count")));
            obj.put("offline_mode", c.getInt(c.getColumnIndexOrThrow("offline_mode")) == 1);
            obj.put("started_at", c.getLong(c.getColumnIndexOrThrow("started_at")));
            obj.put("completed_at", c.getLong(c.getColumnIndexOrThrow("completed_at")));
            obj.put("error_summary", c.getString(c.getColumnIndexOrThrow("error_summary")));
            obj.put("log_path", c.getString(c.getColumnIndexOrThrow("log_path")));
            if (includeRequirements) {
                JSONArray reqArr = new JSONArray();
                for (JSONObject r : listBuildRequirements(id)) reqArr.put(r);
                obj.put("requirements", reqArr);
            }
        } catch (Exception ignored) {
        }
        return obj;
    }

    public void upsertCacheResource(@NonNull JSONObject res) {
        SQLiteDatabase db = getWritableDatabase();
        long now = System.currentTimeMillis();
        ContentValues cv = new ContentValues();
        cv.put("id", res.optString("id"));
        cv.put("resource_type", res.optString("resource_type"));
        cv.put("resource_name", res.optString("resource_name"));
        cv.put("version", res.optString("version"));
        cv.put("platform", res.optString("platform", "linux"));
        cv.put("architecture", res.optString("architecture", "aarch64"));
        cv.put("distribution_id", res.optString("distribution_id", "official"));
        cv.put("checksum", res.optString("checksum", ""));
        cv.put("source_repository", res.optString("source_repository", "official"));
        cv.put("storage_location", res.optString("storage_location", ""));
        cv.put("size_bytes", res.optLong("size_bytes", 0L));
        cv.put("verification_status", res.optString("verification_status", "VERIFIED"));
        cv.put("installation_status", res.optString("installation_status", "INSTALLED"));
        cv.put("compatibility_metadata", res.optString("compatibility_metadata", "{}"));
        cv.put("pinned", res.optBoolean("pinned", false) ? 1 : 0);
        cv.put("usage_count", res.optInt("usage_count", 0));
        cv.put("last_used_at", res.optLong("last_used_at", now));
        cv.put("created_at", res.optLong("created_at", now));
        db.insertWithOnConflict("GLOBAL_CACHE_RESOURCE", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    @Nullable
    public JSONObject getCacheResource(@NonNull String id) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("GLOBAL_CACHE_RESOURCE", null, "id=?", new String[]{id}, null, null, null)) {
            if (c.moveToFirst()) return cacheResourceFromCursor(c);
        }
        return null;
    }

    @NonNull
    public List<JSONObject> listCacheResources(@Nullable String resourceType) {
        List<JSONObject> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        String where = resourceType != null && !resourceType.isEmpty() ? "resource_type=?" : null;
        String[] args = where != null ? new String[]{resourceType} : null;
        try (Cursor c = db.query("GLOBAL_CACHE_RESOURCE", null, where, args, null, null, "last_used_at DESC")) {
            while (c.moveToNext()) out.add(cacheResourceFromCursor(c));
        }
        return out;
    }

    public void recordCacheUsage(@NonNull String usageId, @NonNull String cacheResourceId,
                                 @NonNull String buildJobId, @NonNull String projectId) {
        SQLiteDatabase db = getWritableDatabase();
        long now = System.currentTimeMillis();
        ContentValues cv = new ContentValues();
        cv.put("id", usageId);
        cv.put("cache_resource_id", cacheResourceId);
        cv.put("build_job_id", buildJobId);
        cv.put("project_id", projectId);
        cv.put("usage_timestamp", now);
        db.insertWithOnConflict("CACHE_USAGE", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        db.execSQL("UPDATE GLOBAL_CACHE_RESOURCE SET usage_count = usage_count + 1, last_used_at = ? WHERE id = ?",
            new Object[]{now, cacheResourceId});
    }

    public void setCacheResourcePinned(@NonNull String id, boolean pinned) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("pinned", pinned ? 1 : 0);
        db.update("GLOBAL_CACHE_RESOURCE", cv, "id=?", new String[]{id});
    }

    public void updateCacheVerificationStatus(@NonNull String id, @NonNull String verificationStatus) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("verification_status", verificationStatus);
        db.update("GLOBAL_CACHE_RESOURCE", cv, "id=?", new String[]{id});
    }

    public boolean deleteCacheResource(@NonNull String id) {
        SQLiteDatabase db = getWritableDatabase();
        return db.delete("GLOBAL_CACHE_RESOURCE", "id=?", new String[]{id}) > 0;
    }

    @NonNull
    public JSONObject getCacheHitMissTotals() {
        JSONObject out = new JSONObject();
        SQLiteDatabase db = getReadableDatabase();
        long hits = 0L;
        long misses = 0L;
        try (Cursor c = db.rawQuery("SELECT COALESCE(SUM(cache_hit_count),0), COALESCE(SUM(cache_miss_count),0) FROM BUILD_JOB", null)) {
            if (c.moveToFirst()) {
                hits = c.getLong(0);
                misses = c.getLong(1);
            }
        }
        long total = hits + misses;
        double hitRate = total > 0 ? (hits * 100.0 / total) : 0.0;
        double missRate = total > 0 ? (misses * 100.0 / total) : 0.0;
        try {
            out.put("total_hits", hits);
            out.put("total_misses", misses);
            out.put("hit_rate_percent", Math.round(hitRate * 10.0) / 10.0);
            out.put("miss_rate_percent", Math.round(missRate * 10.0) / 10.0);
        } catch (Exception ignored) {
        }
        return out;
    }

    @NonNull
    private static JSONObject cacheResourceFromCursor(@NonNull Cursor c) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("id", c.getString(c.getColumnIndexOrThrow("id")));
            obj.put("resource_type", c.getString(c.getColumnIndexOrThrow("resource_type")));
            obj.put("resource_name", c.getString(c.getColumnIndexOrThrow("resource_name")));
            obj.put("version", c.getString(c.getColumnIndexOrThrow("version")));
            obj.put("platform", c.getString(c.getColumnIndexOrThrow("platform")));
            obj.put("architecture", c.getString(c.getColumnIndexOrThrow("architecture")));
            obj.put("distribution_id", c.getString(c.getColumnIndexOrThrow("distribution_id")));
            obj.put("checksum", c.getString(c.getColumnIndexOrThrow("checksum")));
            obj.put("source_repository", c.getString(c.getColumnIndexOrThrow("source_repository")));
            obj.put("storage_location", c.getString(c.getColumnIndexOrThrow("storage_location")));
            obj.put("size_bytes", c.getLong(c.getColumnIndexOrThrow("size_bytes")));
            obj.put("verification_status", c.getString(c.getColumnIndexOrThrow("verification_status")));
            obj.put("installation_status", c.getString(c.getColumnIndexOrThrow("installation_status")));
            obj.put("compatibility_metadata", c.getString(c.getColumnIndexOrThrow("compatibility_metadata")));
            obj.put("pinned", c.getInt(c.getColumnIndexOrThrow("pinned")) == 1);
            obj.put("usage_count", c.getInt(c.getColumnIndexOrThrow("usage_count")));
            obj.put("last_used_at", c.getLong(c.getColumnIndexOrThrow("last_used_at")));
            obj.put("created_at", c.getLong(c.getColumnIndexOrThrow("created_at")));
        } catch (Exception ignored) {
        }
        return obj;
    }

    public void upsertDownloadJob(@NonNull JSONObject dl) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("id", dl.optString("id"));
        cv.put("resource_id", dl.optString("resource_id"));
        cv.put("resource_name", dl.optString("resource_name"));
        cv.put("resource_type", dl.optString("resource_type"));
        cv.put("version", dl.optString("version"));
        cv.put("status", dl.optString("status", "DOWNLOADING"));
        cv.put("source", dl.optString("source", ""));
        cv.put("bytes_downloaded", dl.optLong("bytes_downloaded", 0L));
        cv.put("total_bytes", dl.optLong("total_bytes", 0L));
        cv.put("checksum_status", dl.optString("checksum_status", "PENDING"));
        cv.put("retry_count", dl.optInt("retry_count", 0));
        cv.put("error_message", dl.optString("error_message", ""));
        cv.put("started_at", dl.optLong("started_at", System.currentTimeMillis()));
        cv.put("completed_at", dl.optLong("completed_at", 0L));
        db.insertWithOnConflict("DOWNLOAD_JOB", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    @NonNull
    public List<JSONObject> listDownloadJobs(int limit) {
        List<JSONObject> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("DOWNLOAD_JOB", null, null, null, null, null, "started_at DESC", String.valueOf(limit))) {
            while (c.moveToNext()) {
                JSONObject obj = new JSONObject();
                try {
                    obj.put("id", c.getString(c.getColumnIndexOrThrow("id")));
                    obj.put("resource_id", c.getString(c.getColumnIndexOrThrow("resource_id")));
                    obj.put("resource_name", c.getString(c.getColumnIndexOrThrow("resource_name")));
                    obj.put("resource_type", c.getString(c.getColumnIndexOrThrow("resource_type")));
                    obj.put("version", c.getString(c.getColumnIndexOrThrow("version")));
                    obj.put("status", c.getString(c.getColumnIndexOrThrow("status")));
                    obj.put("source", c.getString(c.getColumnIndexOrThrow("source")));
                    obj.put("bytes_downloaded", c.getLong(c.getColumnIndexOrThrow("bytes_downloaded")));
                    obj.put("total_bytes", c.getLong(c.getColumnIndexOrThrow("total_bytes")));
                    obj.put("checksum_status", c.getString(c.getColumnIndexOrThrow("checksum_status")));
                    obj.put("retry_count", c.getInt(c.getColumnIndexOrThrow("retry_count")));
                    obj.put("error_message", c.getString(c.getColumnIndexOrThrow("error_message")));
                    obj.put("started_at", c.getLong(c.getColumnIndexOrThrow("started_at")));
                    obj.put("completed_at", c.getLong(c.getColumnIndexOrThrow("completed_at")));
                } catch (Exception ignored) {
                }
                out.add(obj);
            }
        }
        return out;
    }

    public void insertArtifact(@NonNull JSONObject artifact) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("id", artifact.optString("id"));
        cv.put("build_job_id", artifact.optString("build_job_id"));
        cv.put("project_id", artifact.optString("project_id"));
        cv.put("owner_id", artifact.optString("owner_id", DEFAULT_OWNER_ID));
        cv.put("artifact_type", artifact.optString("artifact_type", "apk"));
        cv.put("storage_location", artifact.optString("storage_location"));
        cv.put("file_size", artifact.optLong("file_size", 0L));
        cv.put("sha256", artifact.optString("sha256", ""));
        cv.put("verification_status", artifact.optString("verification_status", "VERIFIED"));
        JSONObject meta = artifact.optJSONObject("metadata");
        cv.put("metadata_json", meta != null ? meta.toString() : artifact.optString("metadata_json", "{}"));
        cv.put("created_at", artifact.optLong("created_at", System.currentTimeMillis()));
        db.insertWithOnConflict("BUILD_ARTIFACT", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    @Nullable
    public JSONObject getArtifact(@NonNull String artifactId, @NonNull String ownerId) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("BUILD_ARTIFACT", null, "id=? AND owner_id=?",
                new String[]{artifactId, ownerId}, null, null, null)) {
            if (c.moveToFirst()) return artifactFromCursor(c);
        }
        return null;
    }

    @NonNull
    public List<JSONObject> listArtifacts(@Nullable String projectId, @NonNull String ownerId) {
        List<JSONObject> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        String where = projectId != null && !projectId.isEmpty() ? "project_id=? AND owner_id=?" : "owner_id=?";
        String[] args = projectId != null && !projectId.isEmpty() ? new String[]{projectId, ownerId} : new String[]{ownerId};
        try (Cursor c = db.query("BUILD_ARTIFACT", null, where, args, null, null, "created_at DESC")) {
            while (c.moveToNext()) out.add(artifactFromCursor(c));
        }
        return out;
    }

    public boolean updateArtifactLocationAndMetadata(@NonNull String artifactId, @NonNull String ownerId,
                                                     @NonNull String storageLocation, @NonNull JSONObject metadata) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("storage_location", storageLocation);
        cv.put("metadata_json", metadata.toString());
        return db.update("BUILD_ARTIFACT", cv, "id=? AND owner_id=?",
            new String[]{artifactId, ownerId}) > 0;
    }

    public boolean deleteArtifact(@NonNull String artifactId, @NonNull String ownerId) {
        SQLiteDatabase db = getWritableDatabase();
        return db.delete("BUILD_ARTIFACT", "id=? AND owner_id=?",
            new String[]{artifactId, ownerId}) > 0;
    }

    @NonNull
    private static JSONObject artifactFromCursor(@NonNull Cursor c) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("id", c.getString(c.getColumnIndexOrThrow("id")));
            obj.put("build_job_id", c.getString(c.getColumnIndexOrThrow("build_job_id")));
            obj.put("project_id", c.getString(c.getColumnIndexOrThrow("project_id")));
            obj.put("owner_id", c.getString(c.getColumnIndexOrThrow("owner_id")));
            obj.put("artifact_type", c.getString(c.getColumnIndexOrThrow("artifact_type")));
            obj.put("storage_location", c.getString(c.getColumnIndexOrThrow("storage_location")));
            obj.put("file_size", c.getLong(c.getColumnIndexOrThrow("file_size")));
            obj.put("sha256", c.getString(c.getColumnIndexOrThrow("sha256")));
            obj.put("verification_status", c.getString(c.getColumnIndexOrThrow("verification_status")));
            String metaRaw = c.getString(c.getColumnIndexOrThrow("metadata_json"));
            try {
                obj.put("metadata", new JSONObject(metaRaw != null ? metaRaw : "{}"));
            } catch (Exception e) {
                obj.put("metadata", new JSONObject());
            }
            obj.put("created_at", c.getLong(c.getColumnIndexOrThrow("created_at")));
        } catch (Exception ignored) {
        }
        return obj;
    }

    public void upsertSigningConfig(@NonNull JSONObject sc) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("id", sc.optString("id"));
        cv.put("owner_id", sc.optString("owner_id", DEFAULT_OWNER_ID));
        cv.put("project_id", sc.optString("project_id"));
        cv.put("secure_keystore_reference", sc.optString("secure_keystore_reference"));
        cv.put("key_alias", sc.optString("key_alias"));
        cv.put("subject_dn", sc.optString("subject_dn", ""));
        cv.put("sha256_fingerprint", sc.optString("sha256_fingerprint", ""));
        cv.put("created_at", sc.optLong("created_at", System.currentTimeMillis()));
        db.insertWithOnConflict("SIGNING_CONFIG", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        checkpointQuietly(db);
    }

    @Nullable
    public JSONObject getSigningConfigById(@NonNull String id, @NonNull String ownerId) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("SIGNING_CONFIG", null, "id=? AND owner_id=?",
                new String[]{id, ownerId}, null, null, null, "1")) {
            if (c.moveToFirst()) return signingFromCursor(c);
        }
        return null;
    }

    @Nullable
    public JSONObject getSigningConfigForProject(@NonNull String projectId, @NonNull String ownerId) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("SIGNING_CONFIG", null, "project_id=? AND owner_id=?",
                new String[]{projectId, ownerId}, null, null, "created_at DESC", "1")) {
            if (c.moveToFirst()) return signingFromCursor(c);
        }
        return null;
    }

    @NonNull
    public List<JSONObject> listSigningConfigs(@NonNull String ownerId) {
        List<JSONObject> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("SIGNING_CONFIG", null, "owner_id=?", new String[]{ownerId}, null, null, "created_at DESC")) {
            while (c.moveToNext()) out.add(signingFromCursor(c));
        }
        return out;
    }

    public boolean deleteSigningConfig(@NonNull String id, @NonNull String ownerId) {
        SQLiteDatabase db = getWritableDatabase();
        boolean removed = db.delete("SIGNING_CONFIG", "id=? AND owner_id=?", new String[]{id, ownerId}) > 0;
        if (removed) checkpointQuietly(db);
        return removed;
    }

    /**
     * Flushes SQLite WAL frames into the main database file without blocking concurrent writers
     * so keystores and projects survive immediate process termination or Android Recents swipes.
     */
    private static void checkpointQuietly(@NonNull SQLiteDatabase db) {
        try (Cursor c = db.rawQuery("PRAGMA wal_checkpoint(PASSIVE)", null)) {
            if (c != null) c.moveToFirst();
        } catch (Throwable t) {
            ApkBuilderUtils.logWarn("ApkBuilderDB", "WAL passive checkpoint failed", t);
        }
    }

    public void upsertGithubConfig(@NonNull JSONObject cfg) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        long now = System.currentTimeMillis();
        cv.put("owner_id", cfg.optString("owner_id", DEFAULT_OWNER_ID));
        cv.put("connected", cfg.optBoolean("connected", false) ? 1 : 0);
        cv.put("github_username", cfg.optString("github_username", ""));
        cv.put("token_encrypted", cfg.optString("token_encrypted", ""));
        cv.put("token_iv", cfg.optString("token_iv", ""));
        cv.put("token_masked", cfg.optString("token_masked", ""));
        cv.put("repo_owner", cfg.optString("repo_owner", ""));
        cv.put("repo_name", cfg.optString("repo_name", ""));
        cv.put("repo_url", cfg.optString("repo_url", ""));
        cv.put("branch", cfg.optString("branch", "main"));
        cv.put("default_commit_message", cfg.optString("default_commit_message", "Update project files from GitForge Studio"));
        cv.put("author_name", cfg.optString("author_name", ""));
        cv.put("author_email", cfg.optString("author_email", ""));
        cv.put("last_tested_at", cfg.optLong("last_tested_at", 0L));
        cv.put("last_test_status", cfg.optString("last_test_status", ""));
        cv.put("updated_at", cfg.optLong("updated_at", now));
        db.insertWithOnConflict("GITHUB_CONFIG", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    @Nullable
    public JSONObject getGithubConfigRaw(@NonNull String ownerId) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("GITHUB_CONFIG", null, "owner_id=?",
                new String[]{ownerId}, null, null, null)) {
            if (c.moveToFirst()) {
                JSONObject obj = new JSONObject();
                try {
                    obj.put("owner_id", c.getString(c.getColumnIndexOrThrow("owner_id")));
                    obj.put("connected", c.getInt(c.getColumnIndexOrThrow("connected")) == 1);
                    obj.put("github_username", c.getString(c.getColumnIndexOrThrow("github_username")));
                    obj.put("token_encrypted", c.getString(c.getColumnIndexOrThrow("token_encrypted")));
                    obj.put("token_iv", c.getString(c.getColumnIndexOrThrow("token_iv")));
                    obj.put("token_masked", c.getString(c.getColumnIndexOrThrow("token_masked")));
                    obj.put("repo_owner", c.getString(c.getColumnIndexOrThrow("repo_owner")));
                    obj.put("repo_name", c.getString(c.getColumnIndexOrThrow("repo_name")));
                    obj.put("repo_url", c.getString(c.getColumnIndexOrThrow("repo_url")));
                    obj.put("branch", c.getString(c.getColumnIndexOrThrow("branch")));
                    obj.put("default_commit_message", c.getString(c.getColumnIndexOrThrow("default_commit_message")));
                    obj.put("author_name", c.getString(c.getColumnIndexOrThrow("author_name")));
                    obj.put("author_email", c.getString(c.getColumnIndexOrThrow("author_email")));
                    obj.put("last_tested_at", c.getLong(c.getColumnIndexOrThrow("last_tested_at")));
                    obj.put("last_test_status", c.getString(c.getColumnIndexOrThrow("last_test_status")));
                    obj.put("updated_at", c.getLong(c.getColumnIndexOrThrow("updated_at")));
                } catch (Exception ignored) {
                }
                return obj;
            }
        }
        return null;
    }

    public boolean deleteGithubConfig(@NonNull String ownerId) {
        SQLiteDatabase db = getWritableDatabase();
        return db.delete("GITHUB_CONFIG", "owner_id=?", new String[]{ownerId}) > 0;
    }

    public void upsertAiConfig(@NonNull JSONObject cfg) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        long now = System.currentTimeMillis();
        cv.put("owner_id", cfg.optString("owner_id", DEFAULT_OWNER_ID));
        cv.put("connected", cfg.optBoolean("connected", false) ? 1 : 0);
        cv.put("provider", cfg.optString("provider", "auto"));
        cv.put("base_url", cfg.optString("base_url", ""));
        cv.put("api_key_encrypted", cfg.optString("api_key_encrypted", ""));
        cv.put("api_key_iv", cfg.optString("api_key_iv", ""));
        cv.put("api_key_masked", cfg.optString("api_key_masked", ""));
        cv.put("model_id", cfg.optString("model_id", ""));
        cv.put("cached_models_json", cfg.optString("cached_models_json", "[]"));
        cv.put("last_tested_at", cfg.optLong("last_tested_at", 0L));
        cv.put("last_test_status", cfg.optString("last_test_status", ""));
        cv.put("updated_at", cfg.optLong("updated_at", now));
        db.insertWithOnConflict("AI_CONFIG", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    @Nullable
    public JSONObject getAiConfigRaw(@NonNull String ownerId) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("AI_CONFIG", null, "owner_id=?",
                new String[]{ownerId}, null, null, null)) {
            if (c.moveToFirst()) {
                JSONObject obj = new JSONObject();
                try {
                    obj.put("owner_id", c.getString(c.getColumnIndexOrThrow("owner_id")));
                    obj.put("connected", c.getInt(c.getColumnIndexOrThrow("connected")) == 1);
                    obj.put("provider", c.getString(c.getColumnIndexOrThrow("provider")));
                    obj.put("base_url", c.getString(c.getColumnIndexOrThrow("base_url")));
                    obj.put("api_key_encrypted", c.getString(c.getColumnIndexOrThrow("api_key_encrypted")));
                    obj.put("api_key_iv", c.getString(c.getColumnIndexOrThrow("api_key_iv")));
                    obj.put("api_key_masked", c.getString(c.getColumnIndexOrThrow("api_key_masked")));
                    obj.put("model_id", c.getString(c.getColumnIndexOrThrow("model_id")));
                    obj.put("cached_models_json", c.getString(c.getColumnIndexOrThrow("cached_models_json")));
                    obj.put("last_tested_at", c.getLong(c.getColumnIndexOrThrow("last_tested_at")));
                    obj.put("last_test_status", c.getString(c.getColumnIndexOrThrow("last_test_status")));
                    obj.put("updated_at", c.getLong(c.getColumnIndexOrThrow("updated_at")));
                } catch (Exception ignored) {
                }
                return obj;
            }
        }
        return null;
    }

    public boolean deleteAiConfig(@NonNull String ownerId) {
        SQLiteDatabase db = getWritableDatabase();
        return db.delete("AI_CONFIG", "owner_id=?", new String[]{ownerId}) > 0;
    }

    // =========================================================================
    // PERSISTENT AI AGENT SESSIONS, TOOL AUDIT LOGS & ROLLBACK CHECKPOINTS
    // =========================================================================

    public void upsertAgentSession(@NonNull JSONObject s) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        long now = System.currentTimeMillis();
        cv.put("session_id", s.optString("session_id"));
        cv.put("owner_id", s.optString("owner_id", DEFAULT_OWNER_ID));
        cv.put("project_id", s.optString("project_id", ""));
        cv.put("title", s.optString("title", "New AI Session"));
        cv.put("status", s.optString("status", "IDLE"));
        cv.put("auto_approve", s.optBoolean("auto_approve", false) ? 1 : 0);
        cv.put("timeline_json", s.optString("timeline_json", "[]"));
        cv.put("llm_history_json", s.optString("llm_history_json", "[]"));
        cv.put("total_steps", s.optInt("total_steps", 0));
        cv.put("total_tool_calls", s.optInt("total_tool_calls", 0));
        cv.put("total_input_tokens", s.optLong("total_input_tokens", 0L));
        cv.put("total_output_tokens", s.optLong("total_output_tokens", 0L));
        cv.put("max_steps_per_turn", s.optInt("max_steps_per_turn", 12));
        cv.put("max_tokens_per_turn", s.optInt("max_tokens_per_turn", 60000));
        cv.put("created_at", s.optLong("created_at", now));
        cv.put("updated_at", s.optLong("updated_at", now));
        db.insertWithOnConflict("AGENT_SESSION", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        checkpointQuietly(db);
    }

    @Nullable
    public JSONObject getAgentSession(@NonNull String sessionId, @NonNull String ownerId) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("AGENT_SESSION", null, "session_id=? AND owner_id=?",
                new String[]{sessionId, ownerId}, null, null, null, "1")) {
            if (c.moveToFirst()) return agentSessionFromCursor(c, true);
        }
        return null;
    }

    @Nullable
    public JSONObject getLatestAgentSessionForProject(@NonNull String ownerId, @Nullable String projectId) {
        SQLiteDatabase db = getReadableDatabase();
        String cleanProj = projectId != null ? projectId.trim() : "";
        String sel = cleanProj.isEmpty() ? "owner_id=?" : "owner_id=? AND project_id=?";
        String[] selArgs = cleanProj.isEmpty() ? new String[]{ownerId} : new String[]{ownerId, cleanProj};
        try (Cursor c = db.query("AGENT_SESSION", null, sel, selArgs, null, null, "updated_at DESC", "1")) {
            if (c.moveToFirst()) return agentSessionFromCursor(c, true);
        }
        return null;
    }

    @NonNull
    public List<JSONObject> listAgentSessions(@NonNull String ownerId, @Nullable String projectId, int limit) {
        List<JSONObject> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        String cleanProj = projectId != null ? projectId.trim() : "";
        String sel = cleanProj.isEmpty() ? "owner_id=?" : "owner_id=? AND (project_id=? OR project_id='')";
        String[] selArgs = cleanProj.isEmpty() ? new String[]{ownerId} : new String[]{ownerId, cleanProj};
        String lim = String.valueOf(Math.max(1, Math.min(100, limit)));
        try (Cursor c = db.query("AGENT_SESSION", null, sel, selArgs, null, null, "updated_at DESC", lim)) {
            while (c.moveToNext()) out.add(agentSessionFromCursor(c, false));
        }
        return out;
    }

    public boolean deleteAgentSession(@NonNull String sessionId, @NonNull String ownerId) {
        SQLiteDatabase db = getWritableDatabase();
        boolean removed;
        db.beginTransaction();
        try {
            String[] args = new String[]{sessionId, ownerId};
            db.delete("AGENT_AUDIT_LOG", "session_id=? AND owner_id=?", args);
            db.delete("AGENT_CHECKPOINT", "session_id=? AND owner_id=?", args);
            removed = db.delete("AGENT_SESSION", "session_id=? AND owner_id=?", args) > 0;
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        if (removed) checkpointQuietly(db);
        return removed;
    }

    public void insertAgentAuditEntry(@NonNull JSONObject entry) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("id", entry.optString("id"));
        cv.put("session_id", entry.optString("session_id"));
        cv.put("owner_id", entry.optString("owner_id", DEFAULT_OWNER_ID));
        cv.put("project_id", entry.optString("project_id", ""));
        cv.put("step", entry.optInt("step", 0));
        cv.put("tool_name", entry.optString("tool_name", ""));
        cv.put("args_summary", entry.optString("args_summary", ""));
        cv.put("status", entry.optString("status", "DONE"));
        cv.put("mutated", entry.optBoolean("mutated", false) ? 1 : 0);
        if (entry.has("exit_code") && !entry.isNull("exit_code")) {
            cv.put("exit_code", entry.optInt("exit_code"));
        } else {
            cv.putNull("exit_code");
        }
        cv.put("duration_ms", entry.optLong("duration_ms", 0L));
        cv.put("output_snippet", entry.optString("output_snippet", ""));
        cv.put("created_at", entry.optLong("created_at", System.currentTimeMillis()));
        db.insertWithOnConflict("AGENT_AUDIT_LOG", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
    }

    @NonNull
    public List<JSONObject> listAgentAuditLogs(@NonNull String ownerId, @Nullable String sessionId, int limit) {
        List<JSONObject> out = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        String cleanSess = sessionId != null ? sessionId.trim() : "";
        String sel = cleanSess.isEmpty() ? "owner_id=?" : "owner_id=? AND session_id=?";
        String[] selArgs = cleanSess.isEmpty() ? new String[]{ownerId} : new String[]{ownerId, cleanSess};
        String lim = String.valueOf(Math.max(1, Math.min(200, limit)));
        try (Cursor c = db.query("AGENT_AUDIT_LOG", null, sel, selArgs, null, null, "created_at DESC", lim)) {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                try {
                    o.put("id", c.getString(c.getColumnIndexOrThrow("id")));
                    o.put("session_id", c.getString(c.getColumnIndexOrThrow("session_id")));
                    o.put("owner_id", c.getString(c.getColumnIndexOrThrow("owner_id")));
                    o.put("project_id", c.getString(c.getColumnIndexOrThrow("project_id")));
                    o.put("step", c.getInt(c.getColumnIndexOrThrow("step")));
                    o.put("tool_name", c.getString(c.getColumnIndexOrThrow("tool_name")));
                    o.put("args_summary", c.getString(c.getColumnIndexOrThrow("args_summary")));
                    o.put("status", c.getString(c.getColumnIndexOrThrow("status")));
                    o.put("mutated", c.getInt(c.getColumnIndexOrThrow("mutated")) == 1);
                    int ecIdx = c.getColumnIndexOrThrow("exit_code");
                    if (!c.isNull(ecIdx)) o.put("exit_code", c.getInt(ecIdx));
                    o.put("duration_ms", c.getLong(c.getColumnIndexOrThrow("duration_ms")));
                    o.put("output_snippet", c.getString(c.getColumnIndexOrThrow("output_snippet")));
                    o.put("created_at", c.getLong(c.getColumnIndexOrThrow("created_at")));
                } catch (Exception ignored) {
                }
                out.add(o);
            }
        }
        return out;
    }

    public void upsertAgentCheckpoint(@NonNull String batchId, @NonNull String sessionId,
                                      @NonNull String ownerId, @NonNull String projectId,
                                      @NonNull String originalsJson) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues cv = new ContentValues();
        cv.put("batch_id", batchId);
        cv.put("session_id", sessionId);
        cv.put("owner_id", ownerId);
        cv.put("project_id", projectId);
        cv.put("originals_json", originalsJson);
        cv.put("created_at", System.currentTimeMillis());
        db.insertWithOnConflict("AGENT_CHECKPOINT", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
        checkpointQuietly(db);
    }

    @Nullable
    public JSONObject getAgentCheckpoint(@NonNull String batchId, @NonNull String sessionId, @NonNull String ownerId) {
        SQLiteDatabase db = getReadableDatabase();
        try (Cursor c = db.query("AGENT_CHECKPOINT", null, "batch_id=? AND session_id=? AND owner_id=?",
                new String[]{batchId, sessionId, ownerId}, null, null, null, "1")) {
            if (c.moveToFirst()) {
                JSONObject o = new JSONObject();
                try {
                    o.put("batch_id", c.getString(c.getColumnIndexOrThrow("batch_id")));
                    o.put("session_id", c.getString(c.getColumnIndexOrThrow("session_id")));
                    o.put("owner_id", c.getString(c.getColumnIndexOrThrow("owner_id")));
                    o.put("project_id", c.getString(c.getColumnIndexOrThrow("project_id")));
                    o.put("originals_json", c.getString(c.getColumnIndexOrThrow("originals_json")));
                    o.put("created_at", c.getLong(c.getColumnIndexOrThrow("created_at")));
                } catch (Exception ignored) {
                }
                return o;
            }
        }
        return null;
    }

    public boolean deleteAgentCheckpoint(@NonNull String batchId, @NonNull String ownerId) {
        SQLiteDatabase db = getWritableDatabase();
        boolean removed = db.delete("AGENT_CHECKPOINT", "batch_id=? AND owner_id=?", new String[]{batchId, ownerId}) > 0;
        if (removed) checkpointQuietly(db);
        return removed;
    }

    @NonNull
    private static JSONObject agentSessionFromCursor(@NonNull Cursor c, boolean includeFullPayloads) {
        JSONObject o = new JSONObject();
        try {
            o.put("session_id", c.getString(c.getColumnIndexOrThrow("session_id")));
            o.put("owner_id", c.getString(c.getColumnIndexOrThrow("owner_id")));
            o.put("project_id", c.getString(c.getColumnIndexOrThrow("project_id")));
            o.put("title", c.getString(c.getColumnIndexOrThrow("title")));
            o.put("status", c.getString(c.getColumnIndexOrThrow("status")));
            o.put("auto_approve", c.getInt(c.getColumnIndexOrThrow("auto_approve")) == 1);
            String tlRaw = c.getString(c.getColumnIndexOrThrow("timeline_json"));
            int msgCount = 0;
            try {
                msgCount = new JSONArray(tlRaw).length();
            } catch (Exception ignored) {
            }
            o.put("timeline_count", msgCount);
            if (includeFullPayloads) {
                o.put("timeline_json", tlRaw);
                o.put("llm_history_json", c.getString(c.getColumnIndexOrThrow("llm_history_json")));
            }
            o.put("total_steps", c.getInt(c.getColumnIndexOrThrow("total_steps")));
            o.put("total_tool_calls", c.getInt(c.getColumnIndexOrThrow("total_tool_calls")));
            o.put("total_input_tokens", c.getLong(c.getColumnIndexOrThrow("total_input_tokens")));
            o.put("total_output_tokens", c.getLong(c.getColumnIndexOrThrow("total_output_tokens")));
            o.put("max_steps_per_turn", c.getInt(c.getColumnIndexOrThrow("max_steps_per_turn")));
            o.put("max_tokens_per_turn", c.getInt(c.getColumnIndexOrThrow("max_tokens_per_turn")));
            o.put("created_at", c.getLong(c.getColumnIndexOrThrow("created_at")));
            o.put("updated_at", c.getLong(c.getColumnIndexOrThrow("updated_at")));
        } catch (Exception ignored) {
        }
        return o;
    }

    @NonNull
    private static JSONObject signingFromCursor(@NonNull Cursor c) {
        JSONObject obj = new JSONObject();
        try {
            obj.put("id", c.getString(c.getColumnIndexOrThrow("id")));
            obj.put("owner_id", c.getString(c.getColumnIndexOrThrow("owner_id")));
            obj.put("project_id", c.getString(c.getColumnIndexOrThrow("project_id")));
            obj.put("secure_keystore_reference", c.getString(c.getColumnIndexOrThrow("secure_keystore_reference")));
            obj.put("key_alias", c.getString(c.getColumnIndexOrThrow("key_alias")));
            obj.put("subject_dn", c.getString(c.getColumnIndexOrThrow("subject_dn")));
            obj.put("sha256_fingerprint", c.getString(c.getColumnIndexOrThrow("sha256_fingerprint")));
            obj.put("created_at", c.getLong(c.getColumnIndexOrThrow("created_at")));
        } catch (Exception ignored) {
        }
        return obj;
    }
}
