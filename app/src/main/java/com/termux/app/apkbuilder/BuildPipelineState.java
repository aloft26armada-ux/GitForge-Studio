package com.termux.app.apkbuilder;

import androidx.annotation.NonNull;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Backend-enforced 18-state Android APK/AAB Build Pipeline State Machine.
 * Strictly enforces that QUEUED and COMPILING can ONLY be entered after
 * VALIDATING_ENVIRONMENT transitions to READY_TO_BUILD.
 */
public enum BuildPipelineState {
    CREATED(0, "Created"),
    ANALYZING_REQUIREMENTS(5, "Analyzing Requirements"),
    GENERATING_MANIFEST(10, "Generating Manifest"),
    CHECKING_GLOBAL_CACHE(15, "Checking Global Cache"),
    DOWNLOADING_RESOURCES(28, "Downloading Missing Resources"),
    VERIFYING_RESOURCES(40, "Verifying SHA-256 Checksums"),
    INSTALLING_RESOURCES(48, "Installing Cached Resources"),
    PREPARING_ENVIRONMENT(55, "Preparing Build Environment"),
    VALIDATING_ENVIRONMENT(60, "Validating Build Environment"),
    READY_TO_BUILD(65, "Build Environment Ready"),
    QUEUED(68, "Queued for Compilation"),
    COMPILING(78, "Compiling with Gradle"),
    PACKAGING(88, "Packaging Artifact"),
    SIGNING(93, "Signing Artifact"),
    VERIFYING_ARTIFACT(97, "Verifying Artifact"),
    SUCCESS(100, "Build Succeeded"),
    FAILED(100, "Build Failed"),
    CANCELLED(100, "Build Cancelled");

    private final int nominalProgress;
    private final String displayLabel;

    private static final Map<BuildPipelineState, Set<BuildPipelineState>> ALLOWED_TRANSITIONS;

    static {
        EnumMap<BuildPipelineState, Set<BuildPipelineState>> map = new EnumMap<>(BuildPipelineState.class);
        map.put(CREATED, EnumSet.of(ANALYZING_REQUIREMENTS, FAILED, CANCELLED));
        map.put(ANALYZING_REQUIREMENTS, EnumSet.of(GENERATING_MANIFEST, FAILED, CANCELLED));
        map.put(GENERATING_MANIFEST, EnumSet.of(CHECKING_GLOBAL_CACHE, FAILED, CANCELLED));
        map.put(CHECKING_GLOBAL_CACHE, EnumSet.of(DOWNLOADING_RESOURCES, PREPARING_ENVIRONMENT, FAILED, CANCELLED));
        map.put(DOWNLOADING_RESOURCES, EnumSet.of(VERIFYING_RESOURCES, FAILED, CANCELLED));
        map.put(VERIFYING_RESOURCES, EnumSet.of(INSTALLING_RESOURCES, FAILED, CANCELLED));
        map.put(INSTALLING_RESOURCES, EnumSet.of(PREPARING_ENVIRONMENT, FAILED, CANCELLED));
        map.put(PREPARING_ENVIRONMENT, EnumSet.of(VALIDATING_ENVIRONMENT, FAILED, CANCELLED));
        map.put(VALIDATING_ENVIRONMENT, EnumSet.of(READY_TO_BUILD, FAILED, CANCELLED));
        map.put(READY_TO_BUILD, EnumSet.of(QUEUED, FAILED, CANCELLED));
        map.put(QUEUED, EnumSet.of(COMPILING, FAILED, CANCELLED));
        map.put(COMPILING, EnumSet.of(PACKAGING, FAILED, CANCELLED));
        map.put(PACKAGING, EnumSet.of(SIGNING, VERIFYING_ARTIFACT, FAILED, CANCELLED));
        map.put(SIGNING, EnumSet.of(VERIFYING_ARTIFACT, FAILED, CANCELLED));
        map.put(VERIFYING_ARTIFACT, EnumSet.of(SUCCESS, FAILED, CANCELLED));
        map.put(SUCCESS, EnumSet.noneOf(BuildPipelineState.class));
        map.put(FAILED, EnumSet.noneOf(BuildPipelineState.class));
        map.put(CANCELLED, EnumSet.noneOf(BuildPipelineState.class));
        ALLOWED_TRANSITIONS = Collections.unmodifiableMap(map);
    }

    BuildPipelineState(int nominalProgress, @NonNull String displayLabel) {
        this.nominalProgress = nominalProgress;
        this.displayLabel = displayLabel;
    }

    public int getNominalProgress() {
        return nominalProgress;
    }

    @NonNull
    public String getDisplayLabel() {
        return displayLabel;
    }

    public boolean isTerminal() {
        return this == SUCCESS || this == FAILED || this == CANCELLED;
    }

    public boolean canTransitionTo(@NonNull BuildPipelineState next) {
        Set<BuildPipelineState> allowed = ALLOWED_TRANSITIONS.get(this);
        return allowed != null && allowed.contains(next);
    }

    @NonNull
    public BuildPipelineState requireTransitionTo(@NonNull BuildPipelineState next) {
        if (!canTransitionTo(next)) {
            throw new IllegalStateException(
                "Illegal build pipeline state transition: " + this.name() + " -> " + next.name()
                    + ". Compilation is strictly blocked until VALIDATING_ENVIRONMENT reaches READY_TO_BUILD."
            );
        }
        return next;
    }

}
