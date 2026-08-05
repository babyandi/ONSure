package io.onsure.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.onsure.platform.UniversalValidationProfile.Outcome;
import io.onsure.platform.UniversalValidationProfile.Phase;
import io.onsure.platform.UniversalValidationProfile.Profile;
import io.onsure.platform.UniversalValidationProfile.Step;
import io.onsure.platform.UniversalValidationProfile.StepKind;
import io.onsure.platform.UniversalValidationProfile.VerificationGroup;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.Set;

/** Runs one target-neutral profile and persists a non-final, four-phase receipt. */
public final class UniversalValidationRunner {
    private static final long MAX_OPENAPI_CONTRACT_BYTES = 16L * 1024 * 1024;
    private static final long MAX_NODE_MANIFEST_BYTES = 5L * 1024 * 1024;
    private static final List<String> NODE_DEPENDENCY_SECTIONS = List.of(
            "dependencies", "devDependencies", "optionalDependencies", "peerDependencies");
    private static final List<Path> TRUSTED_EXECUTABLE_DIRECTORIES = List.of(
            Path.of("/usr/local/sbin"), Path.of("/usr/local/bin"), Path.of("/usr/sbin"),
            Path.of("/usr/bin"), Path.of("/sbin"), Path.of("/bin"));
    private static final String TRUSTED_PROCESS_PATH = TRUSTED_EXECUTABLE_DIRECTORIES.stream()
            .map(Path::toString).collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator));
    public static final String CONTRACT = "ONSURE_UNIVERSAL_VALIDATION_RUN_V1";
    public static final String RECEIPT_FILE = "universal-validation-result.json";

    interface StepExecutor {
        StepExecution execute(Step step, Path snapshotRoot) throws Exception;

        default StepExecution probe(Path snapshotRoot) throws Exception {
            return new StepExecution(Outcome.PASS_NONFINAL, 0, "INJECTED_EXECUTOR", false,
                    "SANDBOX_PROBE_NOT_REQUIRED_FOR_INJECTED_EXECUTOR");
        }

        default StepExecution probe(
                Path snapshotRoot,
                List<String> requiredExecutables,
                List<UniversalValidationProfile.EnvironmentRequirement> requirements) throws Exception {
            return probe(snapshotRoot);
        }
    }

    public record StepExecution(
            Outcome outcome,
            int exitCode,
            String output,
            boolean outputTruncated,
            String reason) {
        public StepExecution {
            if (outcome == null) throw new IllegalArgumentException("STEP_OUTCOME_REQUIRED");
            output = output == null ? "" : output;
            reason = reason == null || reason.isBlank() ? "UNSPECIFIED" : reason;
        }
    }

    public record StepResult(
            String stepId,
            Phase phase,
            StepKind kind,
            boolean required,
            Outcome outcome,
            int exitCode,
            String outputSha256,
            String environmentSha256,
            String logFile,
            boolean outputTruncated,
            String reason,
            Instant startedAt,
            Instant completedAt) {}

    public record RunResult(
            String contract,
            String profileId,
            Path sourceRoot,
            Path snapshotRoot,
            String sourceDigest,
            String snapshotDigest,
            boolean sourceMutationDetected,
            List<UniversalValidationProfile.EnvironmentRequirement> environmentRequirements,
            Map<Phase, Outcome> phaseOutcomes,
            Map<VerificationGroup, Outcome> groupOutcomes,
            Outcome overallOutcome,
            List<StepResult> steps,
            Map<Phase, String> notRunReasons,
            Instant startedAt,
            Instant completedAt,
            boolean finalClaimAllowed,
            String assuranceClass,
            Path receiptFile,
            String receiptSha256) {}

    private final StepExecutor executor;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final ObjectMapper yamlMapper = new ObjectMapper(YAMLFactory.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());

    public UniversalValidationRunner() {
        this(new SandboxedValidationStepExecutor());
    }

    UniversalValidationRunner(StepExecutor executor) {
        this.executor = java.util.Objects.requireNonNull(executor, "executor");
    }

    public RunResult run(Profile profile, Path runRoot) throws Exception {
        return run(profile, runRoot, null, null, null);
    }

    RunResult run(Profile profile, Path runRoot,
            EnvironmentRequirementProfile.Loaded environmentProfile) throws Exception {
        return run(profile, runRoot, environmentProfile, null, null);
    }

    RunResult run(Profile profile, Path runRoot,
            EnvironmentRequirementProfile.Loaded environmentProfile,
            ReviewedExecutionProfile.Loaded executionProfile) throws Exception {
        return run(profile, runRoot, environmentProfile, executionProfile, null);
    }

    RunResult run(Profile profile, Path runRoot,
            EnvironmentRequirementProfile.Loaded environmentProfile,
            ReviewedExecutionProfile.Loaded executionProfile,
            Map<String, Object> suppliedTargetProvenance) throws Exception {
        verifyEnvironmentProfileBinding(profile, environmentProfile);
        verifyExecutionProfileBinding(profile, executionProfile);
        Instant started = Instant.now();
        Path root = requireRunRoot(profile.sourceRoot(), runRoot);
        Files.createDirectories(root);
        Path snapshotPath = root.resolve("execution-source");
        ValidationSourceSnapshot.Snapshot snapshot = ValidationSourceSnapshot.create(
                profile.sourceRoot(), snapshotPath);

        boolean provenanceSuppliedByRegistration = suppliedTargetProvenance != null;
        Map<String, Object> targetProvenance;
        String provenanceBindingState;
        String provenanceBindingReason;
        boolean provenanceBeforeValid;
        try {
            targetProvenance = suppliedTargetProvenance == null
                    ? new TargetProvenanceService(root).capture(
                            profile.sourceRoot(), snapshot.sourceDigestBefore(), "AUTO")
                    : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(suppliedTargetProvenance));
            TargetProvenanceService.verifyRunBinding(targetProvenance, profile.sourceRoot(),
                    snapshot.sourceDigestBefore(), snapshot.snapshotDigest());
            provenanceBindingState = "VERIFIED_BEFORE_EXECUTION";
            provenanceBindingReason = "REPOSITORY_COMMIT_AND_SNAPSHOT_MANIFEST_BOUND";
            provenanceBeforeValid = true;
        } catch (Exception invalid) {
            targetProvenance = new TargetProvenanceService(root).capture(
                    profile.sourceRoot(), snapshot.sourceDigestBefore(), "AUTO");
            provenanceBindingState = "BLOCKED_BEFORE_EXECUTION";
            provenanceBindingReason = safeProvenanceReason(invalid);
            provenanceBeforeValid = false;
        }

        Map<String, Outcome> outcomes = new LinkedHashMap<>();
        List<StepResult> results = new ArrayList<>();
        boolean sourceMutation = false;
        String environmentDescription = environmentDescription();
        String environmentSha256 = Hashing.sha256(environmentDescription);
        Path logRoot = root.resolve("step-logs");
        Files.createDirectories(logRoot);
        for (Step step : profile.steps()) {
            List<String> unsatisfied = step.dependsOn().stream()
                    .filter(id -> outcomes.get(id) != Outcome.PASS_NONFINAL).toList();
            StepExecution execution;
            Instant stepStarted = Instant.now();
            if (!provenanceBeforeValid) {
                execution = new StepExecution(Outcome.NOT_RUN, -1, "", false,
                        "TARGET_PROVENANCE_NOT_PASS:" + provenanceBindingReason);
            } else if (!unsatisfied.isEmpty()) {
                execution = new StepExecution(Outcome.NOT_RUN, -1, "", false,
                        "DEPENDENCY_NOT_PASS:" + String.join(",", unsatisfied));
            } else if (!step.executable()) {
                execution = executeInternal(profile, step, snapshot.snapshotRoot(), results,
                        logRoot, environmentSha256);
            } else {
                execution = executor.execute(step, snapshot.snapshotRoot());
                execution = verifyExecutableEvidence(step, execution, snapshot.snapshotRoot());
            }
            Instant stepCompleted = Instant.now();
            Path logFile = logRoot.resolve(step.stepId() + ".log");
            atomicWrite(logFile, execution.output().getBytes(StandardCharsets.UTF_8));
            outcomes.put(step.stepId(), execution.outcome());
            results.add(new StepResult(step.stepId(), step.phase(), step.kind(), step.required(), execution.outcome(),
                    execution.exitCode(), Hashing.sha256(execution.output()), environmentSha256,
                    logFile.toString(), execution.outputTruncated(), execution.reason(),
                    stepStarted, stepCompleted));
            if (!ValidationSourceSnapshot.sourceUnchanged(snapshot)) {
                sourceMutation = true;
                outcomes.put("structure.inventory", Outcome.FAIL);
                break;
            }
        }

        StepExecution finalEvidence = validateEvidence(results, logRoot, environmentSha256);
        if (!provenanceBeforeValid) {
            finalEvidence = new StepExecution(Outcome.BLOCKED, -1, "", false,
                    "TARGET_PROVENANCE_BLOCKED_BEFORE_EXECUTION:" + provenanceBindingReason);
        } else {
            try {
                TargetProvenanceService.verifyRunBinding(targetProvenance, profile.sourceRoot(),
                        snapshot.sourceDigestBefore(), snapshot.snapshotDigest());
                provenanceBindingState = "VERIFIED_BEFORE_AND_AFTER";
                provenanceBindingReason = "REPOSITORY_COMMIT_AND_SNAPSHOT_MANIFEST_STABLE";
            } catch (Exception invalidAfter) {
                provenanceBindingState = "INVALID_EVIDENCE_AFTER_EXECUTION";
                provenanceBindingReason = safeProvenanceReason(invalidAfter);
                finalEvidence = new StepExecution(Outcome.FAIL, -1, "", false,
                        "TARGET_PROVENANCE_CHANGED_AFTER_EXECUTION:" + provenanceBindingReason);
            }
        }
        Path finalEvidenceLog = logRoot.resolve("evidence.finalize.log");
        atomicWrite(finalEvidenceLog, finalEvidence.output().getBytes(StandardCharsets.UTF_8));
        Map<Phase, Outcome> phaseOutcomes = new EnumMap<>(profile.phaseOutcomes(outcomes));
        if (!provenanceBeforeValid) phaseOutcomes.put(Phase.STRUCTURE_STATIC, Outcome.BLOCKED);
        if (sourceMutation) phaseOutcomes.put(Phase.STRUCTURE_STATIC, Outcome.FAIL);
        Map<VerificationGroup, Outcome> groupOutcomes = new EnumMap<>(profile.groupOutcomes(outcomes));
        if (!provenanceBeforeValid) groupOutcomes.put(VerificationGroup.STRUCTURE, Outcome.BLOCKED);
        if (sourceMutation) groupOutcomes.put(VerificationGroup.STRUCTURE, Outcome.FAIL);
        if (finalEvidence.outcome() == Outcome.FAIL) {
            groupOutcomes.put(VerificationGroup.EVIDENCE_DECISION, Outcome.FAIL);
        }
        Outcome overall = UniversalValidationProfile.aggregate(new ArrayList<>(groupOutcomes.values()));
        Map<String, Object> scorecard = ValidationScorecard.calculate(
                results, phaseOutcomes, groupOutcomes, overall,
                finalEvidence.outcome() == Outcome.PASS_NONFINAL);
        Instant completed = Instant.now();
        Path receipt = root.resolve(RECEIPT_FILE);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("contract", CONTRACT);
        body.put("profile_id", profile.profileId());
        body.put("source_root", profile.sourceRoot().toString());
        body.put("snapshot_root", snapshot.snapshotRoot().toString());
        body.put("source_digest", snapshot.sourceDigestBefore());
        body.put("snapshot_digest", snapshot.snapshotDigest());
        body.put("source_mutation_detected", sourceMutation);
        body.put("target_provenance", targetProvenance);
        body.put("target_provenance_binding", Map.of(
                "contract", "ONSURE_TARGET_PROVENANCE_RUN_BINDING_V1",
                "state", provenanceBindingState,
                "reason", provenanceBindingReason,
                "provenance_sha256", targetProvenance.get("provenance_sha256"),
                "supplied_by_registration", provenanceSuppliedByRegistration,
                "source_sha256", snapshot.sourceDigestBefore(),
                "snapshot_sha256", snapshot.snapshotDigest(),
                "snapshot_manifest_sha256", targetProvenance.get("snapshot_manifest_sha256"),
                "final_claim_allowed", false));
        body.put("technologies", profile.technologies().stream().sorted().toList());
        body.put("environment_requirements", profile.environmentRequirements());
        body.put("environment_requirements_sha256",
                EnvironmentRequirementProfile.semanticDigest(profile.environmentRequirements()));
        if (environmentProfile != null) {
            verifyEnvironmentProfileBinding(profile, environmentProfile);
            body.put("external_environment_profile", Map.of(
                    "contract", EnvironmentRequirementProfile.CONTRACT,
                    "profile_id", environmentProfile.profileId(),
                    "semantic_sha256", environmentProfile.semanticSha256(),
                    "source_file_sha256", environmentProfile.sourceFileSha256()));
        }
        if (executionProfile != null) {
            verifyExecutionProfileBinding(profile, executionProfile);
            body.put("external_execution_profile", Map.of(
                    "contract", ReviewedExecutionProfile.CONTRACT,
                    "profile_id", executionProfile.profileId(),
                    "review_state", ReviewedExecutionProfile.REVIEW_STATE,
                    "source_sha256", executionProfile.sourceSha256(),
                    "source_file_sha256", executionProfile.sourceFileSha256()));
        }
        Map<String, Object> environmentEvidence = new LinkedHashMap<>();
        environmentEvidence.put("description", environmentDescription);
        environmentEvidence.put("sha256", environmentSha256);
        body.put("environment_evidence", environmentEvidence);
        body.put("phase_outcomes", phaseOutcomes);
        body.put("verification_group_outcomes", groupOutcomes);
        body.put("overall_outcome", overall);
        boolean realTargetEvidenceEligible = Boolean.TRUE.equals(
                targetProvenance.get("real_target_universality_eligible"))
                && "REAL_REPOSITORY".equals(targetProvenance.get("target_classification"))
                && "VERIFIED_BEFORE_AND_AFTER".equals(provenanceBindingState)
                && overall == Outcome.PASS_NONFINAL
                && finalEvidence.outcome() == Outcome.PASS_NONFINAL
                && !sourceMutation;
        body.put("real_target_universality_evidence_eligible", realTargetEvidenceEligible);
        body.put("scorecard", scorecard);
        body.put("steps", results);
        Map<String, Object> finalEvidenceIntegrity = new LinkedHashMap<>();
        finalEvidenceIntegrity.put("contract", "ONSURE_PASS_EVIDENCE_FINALIZATION_V1");
        finalEvidenceIntegrity.put("outcome", finalEvidence.outcome());
        finalEvidenceIntegrity.put("verified_pass_step_count", results.stream()
                .filter(result -> result.outcome() == Outcome.PASS_NONFINAL).count());
        finalEvidenceIntegrity.put("output_sha256", Hashing.sha256(finalEvidence.output()));
        finalEvidenceIntegrity.put("environment_sha256", environmentSha256);
        finalEvidenceIntegrity.put("log_file", finalEvidenceLog.toString());
        finalEvidenceIntegrity.put("reason", finalEvidence.reason());
        body.put("final_evidence_integrity", finalEvidenceIntegrity);
        body.put("not_run_reasons", profile.notRunReasons());
        body.put("started_at", started.toString());
        body.put("completed_at", completed.toString());
        body.put("assurance_class", "SELF_VALIDATION_NONFINAL");
        body.put("final_claim_allowed", false);
        atomicWrite(receipt, mapper.writeValueAsBytes(body));
        String receiptSha = Hashing.file(receipt);
        return new RunResult(CONTRACT, profile.profileId(), profile.sourceRoot(), snapshot.snapshotRoot(),
                snapshot.sourceDigestBefore(), snapshot.snapshotDigest(), sourceMutation,
                profile.environmentRequirements(),
                Map.copyOf(phaseOutcomes), Map.copyOf(groupOutcomes), overall, List.copyOf(results),
                profile.notRunReasons(), started, completed, false,
                "SELF_VALIDATION_NONFINAL", receipt, receiptSha);
    }

    private static String safeProvenanceReason(Exception error) {
        String value = error.getMessage();
        if (value != null && value.matches("[A-Z0-9_.:-]{1,240}")) return value;
        return "TARGET_PROVENANCE_VALIDATION_ERROR:" + error.getClass().getSimpleName();
    }

    private static void verifyEnvironmentProfileBinding(Profile profile,
            EnvironmentRequirementProfile.Loaded environmentProfile) throws Exception {
        if (environmentProfile == null) return;
        if (!profile.environmentRequirements().containsAll(environmentProfile.requirements())) {
            throw new IllegalArgumentException("ENVIRONMENT_PROFILE_REQUIREMENT_BINDING_MISMATCH");
        }
        if (!Hashing.file(environmentProfile.sourceFile()).equals(environmentProfile.sourceFileSha256())) {
            throw new IllegalStateException("ENVIRONMENT_PROFILE_SOURCE_CHANGED");
        }
    }

    private static void verifyExecutionProfileBinding(Profile profile,
            ReviewedExecutionProfile.Loaded executionProfile) throws Exception {
        if (executionProfile == null) return;
        boolean nodeIntegrityRequired = profile.steps().stream()
                .anyMatch(step -> "node.manifest-lock-consistency".equals(step.stepId()));
        List<Step> boundSteps = executionProfile.pack().detect(profile.sourceRoot()).steps().stream()
                .map(step -> StandardValidationProfileDetector.withCoreGates(
                        step, "environment.preflight", nodeIntegrityRequired))
                .toList();
        if (!profile.sourceRoot().equals(executionProfile.sourceRoot())
                || !containsSafelyAugmentedReviewedSteps(profile.steps(), boundSteps)) {
            throw new IllegalArgumentException("EXECUTION_PROFILE_BINDING_MISMATCH");
        }
        if (!Hashing.file(executionProfile.sourceFile()).equals(executionProfile.sourceFileSha256())) {
            throw new IllegalStateException("EXECUTION_PROFILE_SOURCE_FILE_CHANGED");
        }
        if (!Hashing.tree(profile.sourceRoot(), Hashing.sourceFiles(profile.sourceRoot()))
                .equals(executionProfile.sourceSha256())) {
            throw new IllegalStateException("EXECUTION_PROFILE_TARGET_SOURCE_CHANGED");
        }
    }

    /**
     * Verifies the submitted reviewed contribution against the detector's effective plan.
     * The detector may add mandatory dependency gates after packs contribute their steps;
     * those dependencies are execution-plan hardening, not a mutation of the reviewed
     * command, kind, phase, timeout, working directory, or required state.
     */
    private static boolean containsSafelyAugmentedReviewedSteps(
            List<Step> effectiveSteps, List<Step> reviewedSteps) {
        Map<String, Step> effectiveById = effectiveSteps.stream()
                .collect(java.util.stream.Collectors.toMap(Step::stepId, step -> step));
        for (Step reviewed : reviewedSteps) {
            Step effective = effectiveById.get(reviewed.stepId());
            if (effective == null
                    || effective.phase() != reviewed.phase()
                    || effective.kind() != reviewed.kind()
                    || effective.required() != reviewed.required()
                    || !effective.command().equals(reviewed.command())
                    || !effective.workingDirectory().equals(reviewed.workingDirectory())
                    || !effective.timeout().equals(reviewed.timeout())
                    || !effective.dependsOn().containsAll(reviewed.dependsOn())) {
                return false;
            }
        }
        return true;
    }

    private StepExecution executeInternal(Profile profile, Step step, Path snapshotRoot,
            List<StepResult> previousResults, Path logRoot, String environmentSha256) {
        try {
            return switch (step.kind()) {
                case ENVIRONMENT_PREFLIGHT -> validateEnvironment(profile, snapshotRoot);
                case INVENTORY -> validateStructureInventory(snapshotRoot);
                case STATIC_ANALYSIS -> "node.manifest-lock-consistency".equals(step.stepId())
                        ? validateNodeManifestLock(snapshotRoot)
                        : missingPack("STATIC_ANALYSIS_PACK_NOT_INSTALLED");
                case VALIDATOR_META_CHECK -> validateProfile(profile, snapshotRoot);
                case API_CONTRACT -> validateOpenApi(snapshotRoot, step);
                case DATABASE_MIGRATION -> validateMigrations(snapshotRoot);
                case EVIDENCE_VERIFICATION -> validateEvidence(
                        previousResults, logRoot, environmentSha256);
                case NEGATIVE_TEST -> new StepExecution(Outcome.NOT_RUN, -1, "", false,
                        "NEGATIVE_AND_FAILURE_PATH_PACK_NOT_INSTALLED");
                case RETRY_TEST -> new StepExecution(Outcome.NOT_RUN, -1, "", false,
                        "RETRY_PATH_PACK_NOT_INSTALLED");
                case BLOCKING_TEST -> new StepExecution(Outcome.NOT_RUN, -1, "", false,
                        "BLOCKING_PATH_PACK_NOT_INSTALLED");
                case E2E_REQUEST_FLOW -> missingPack("E2E_REQUEST_FLOW_PACK_NOT_INSTALLED");
                case E2E_RENDER_OR_PRODUCE -> missingPack("E2E_RENDER_OR_PRODUCE_PACK_NOT_INSTALLED");
                case E2E_ARTIFACT_READBACK -> missingPack("E2E_ARTIFACT_READBACK_PACK_NOT_INSTALLED");
                case E2E_TESTER_CHECK -> missingPack("E2E_TESTER_CHECK_PACK_NOT_INSTALLED");
                case E2E_AUDIT_CHECK -> missingPack("E2E_AUDIT_CHECK_PACK_NOT_INSTALLED");
                case E2E_EXPOSURE_DECISION -> missingPack("E2E_EXPOSURE_DECISION_PACK_NOT_INSTALLED");
                case WORKFLOW_LINEAGE -> missingPack("WORKFLOW_LINEAGE_PACK_NOT_INSTALLED");
                case INTERRUPTION_TEST -> missingPack("INTERRUPTION_TEST_PACK_NOT_INSTALLED");
                case RESUME_TEST -> missingPack("RESUME_TEST_PACK_NOT_INSTALLED");
                case ROLLBACK_TEST -> missingPack("ROLLBACK_TEST_PACK_NOT_INSTALLED");
                case RERUN_TEST -> missingPack("RERUN_TEST_PACK_NOT_INSTALLED");
                default -> new StepExecution(Outcome.NOT_RUN, -1, "", false,
                        "INTERNAL_VALIDATOR_NOT_IMPLEMENTED:" + step.kind());
            };
        } catch (Exception error) {
            return new StepExecution(Outcome.FAIL, -1, "", false,
                    "INTERNAL_VALIDATION_ERROR:" + error.getClass().getSimpleName());
        }
    }

    private static StepExecution missingPack(String reason) {
        return new StepExecution(Outcome.NOT_RUN, -1, "", false, reason);
    }

    static StepExecution verifyExecutableEvidence(
            Step step, StepExecution execution, Path snapshotRoot) {
        if (execution.outcome() != Outcome.PASS_NONFINAL || step.kind() != StepKind.WORKFLOW_LINEAGE) {
            return execution;
        }
        StepExecution verified = new WorkflowLineageReceiptVerifier().verify(snapshotRoot);
        String combined = execution.output() + "\n--- ONSURE WORKFLOW LINEAGE READ-BACK ---\n"
                + verified.output();
        if (verified.outcome() != Outcome.PASS_NONFINAL) {
            return new StepExecution(verified.outcome(), verified.exitCode(), combined,
                    execution.outputTruncated() || verified.outputTruncated(), verified.reason());
        }
        return new StepExecution(Outcome.PASS_NONFINAL, execution.exitCode(), combined,
                execution.outputTruncated(), verified.reason());
    }

    private StepExecution validateEnvironment(Profile profile, Path snapshotRoot) throws Exception {
        List<String> requiredExecutables = profile.steps().stream().filter(Step::executable)
                .map(step -> Path.of(step.command().get(0)).getFileName().toString()).distinct().sorted().toList();
        List<String> missing = new ArrayList<>();
        requiredExecutables.stream().filter(executable -> executablePath(executable) == null)
                .map(executable -> "command:" + executable).forEach(missing::add);
        List<String> optionalMissing = new ArrayList<>();
        List<String> requirementObservations = new ArrayList<>();
        for (var requirement : profile.environmentRequirements()) {
            boolean present = requirementPresent(requirement, snapshotRoot);
            requirementObservations.add(requirement.requirementId() + ":" + requirement.kind() + ":"
                    + (present ? "PASS_NONFINAL" : requirement.required() ? "MISSING_REQUIRED" : "MISSING_OPTIONAL"));
            if (!present) {
                (requirement.required() ? missing : optionalMissing).add(requirement.requirementId());
            }
        }
        String report = "os=" + System.getProperty("os.name", "unknown") + "\njava="
                + System.getProperty("java.version", "unknown") + "\nrequired_executables=" + requiredExecutables
                + "\ndeclared_requirements=" + profile.environmentRequirements().stream()
                        .map(value -> value.requirementId() + ":" + value.kind()).toList()
                + "\nenvironment_requirements_sha256="
                + EnvironmentRequirementProfile.semanticDigest(profile.environmentRequirements())
                + "\nrequirement_observations=" + requirementObservations
                + "\nmissing_required=" + missing + "\nmissing_optional=" + optionalMissing;
        if (!missing.isEmpty()) {
            return new StepExecution(Outcome.BLOCKED, -1, report, false,
                    "REQUIRED_ENVIRONMENT_MISSING:" + String.join(",", missing));
        }
        boolean requiresSandboxRequirementProbe = profile.environmentRequirements().stream()
                .filter(UniversalValidationProfile.EnvironmentRequirement::required)
                .anyMatch(requirement -> requirement.kind()
                        == UniversalValidationProfile.RequirementKind.EXECUTABLE
                        || requirement.kind()
                        == UniversalValidationProfile.RequirementKind.FONT_FAMILY);
        if (requiredExecutables.isEmpty() && !requiresSandboxRequirementProbe) {
            return new StepExecution(Outcome.PASS_NONFINAL, 0, report, false,
                    "INTERNAL_VALIDATORS_REQUIRE_NO_PROCESS_SANDBOX");
        }
        StepExecution probe = executor.probe(
                snapshotRoot, requiredExecutables, profile.environmentRequirements());
        if (probe.outcome() != Outcome.PASS_NONFINAL) {
            return new StepExecution(probe.outcome(), probe.exitCode(), report + "\n" + probe.output(),
                    probe.outputTruncated(), probe.reason());
        }
        return new StepExecution(Outcome.PASS_NONFINAL, 0, report + "\n" + probe.output(), false,
                "REQUIRED_EXECUTABLES_AND_SANDBOX_AVAILABLE");
    }

    private StepExecution validateNodeManifestLock(Path snapshotRoot) {
        Path manifest = snapshotRoot.resolve("package.json").normalize();
        Path lock = snapshotRoot.resolve("package-lock.json").normalize();
        if (!Files.exists(manifest, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return new StepExecution(Outcome.PASS_NONFINAL, 0, "manifest=NOT_APPLICABLE", false,
                    "NODE_MANIFEST_NOT_APPLICABLE");
        }
        if (!safeNodeManifest(manifest)) return nodeIntegrityFailure("MANIFEST_FILE_INVALID", "");
        try {
            JsonNode packageBody = mapper.readTree(Files.readAllBytes(manifest));
            if (!packageBody.isObject()) return nodeIntegrityFailure("MANIFEST_ROOT_INVALID", "");
            boolean dependenciesDeclared = NODE_DEPENDENCY_SECTIONS.stream()
                    .anyMatch(section -> !dependencyMap(packageBody.path(section)).isEmpty());
            if (!Files.exists(lock, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return dependenciesDeclared
                        ? nodeIntegrityFailure("LOCK_FILE_REQUIRED_MISSING", "dependencies_declared=true")
                        : new StepExecution(Outcome.PASS_NONFINAL, 0,
                                "lock=NOT_APPLICABLE\ndependencies_declared=false", false,
                                "NODE_LOCK_NOT_REQUIRED");
            }
            if (!safeNodeManifest(lock)) return nodeIntegrityFailure("LOCK_FILE_INVALID", "");
            JsonNode lockBody = mapper.readTree(Files.readAllBytes(lock));
            JsonNode lockRoot = lockBody.path("packages").path("");
            if (!lockRoot.isObject()) return nodeIntegrityFailure("LOCK_ROOT_INVALID", "");
            List<String> drift = new ArrayList<>();
            for (String section : NODE_DEPENDENCY_SECTIONS) {
                Map<String, String> declared = dependencyMap(packageBody.path(section));
                Map<String, String> locked = dependencyMap(lockRoot.path(section));
                if (!declared.equals(locked)) drift.add(section);
            }
            if (!drift.isEmpty()) {
                return nodeIntegrityFailure("DEPENDENCY_MISMATCH",
                        "mismatched_sections=" + String.join(",", drift));
            }
            return new StepExecution(Outcome.PASS_NONFINAL, 0,
                    "manifest_lock_consistent=true\ndependencies_declared=" + dependenciesDeclared,
                    false, "NODE_MANIFEST_LOCK_CONSISTENT");
        } catch (Exception error) {
            return nodeIntegrityFailure("READ_FAILED", "error=" + error.getClass().getSimpleName());
        }
    }

    private static StepExecution nodeIntegrityFailure(String reason, String output) {
        return new StepExecution(Outcome.FAIL, -1, output, false,
                "NODE_MANIFEST_LOCK_INVALID:" + reason);
    }

    private static boolean safeNodeManifest(Path path) {
        try {
            return Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && !Files.isSymbolicLink(path) && Files.size(path) <= MAX_NODE_MANIFEST_BYTES;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static Map<String, String> dependencyMap(JsonNode value) {
        if (!value.isObject()) return Map.of();
        Map<String, String> result = new java.util.TreeMap<>();
        value.fields().forEachRemaining(entry -> result.put(
                entry.getKey(), entry.getValue().isTextual()
                        ? entry.getValue().asText() : entry.getValue().toString()));
        return Map.copyOf(result);
    }

    private static boolean requirementPresent(
            UniversalValidationProfile.EnvironmentRequirement requirement, Path snapshotRoot) {
        return switch (requirement.kind()) {
            case EXECUTABLE -> executablePath(requirement.value()) != null;
            case SOURCE_FILE -> safeSourcePath(snapshotRoot, requirement.value(), false, false);
            case SOURCE_DIRECTORY -> safeSourcePath(snapshotRoot, requirement.value(), true, false);
            case EXECUTABLE_SOURCE_FILE -> safeSourcePath(snapshotRoot, requirement.value(), false, true);
            case FONT_FAMILY -> fontAvailable(requirement.value());
        };
    }

    private static boolean safeSourcePath(Path root, String relative, boolean directory, boolean executable) {
        Path value = root.resolve(relative).normalize();
        if (!value.startsWith(root) || Files.isSymbolicLink(value)) return false;
        boolean expectedType = directory
                ? Files.isDirectory(value, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                : Files.isRegularFile(value, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        return expectedType && (!executable || Files.isExecutable(value));
    }

    private static boolean fontAvailable(String family) {
        Path fcMatch = executablePath("fc-match");
        if (fcMatch == null) return false;
        try {
            BoundedProcessRunner.Result result = BoundedProcessRunner.run(
                    List.of(fcMatch.toString(), "--format=%{family}", "--", family),
                    Path.of(System.getProperty("java.io.tmpdir", "/tmp")), java.time.Duration.ofSeconds(5),
                    65_536, Map.of("PATH", TRUSTED_PROCESS_PATH),
                    "UNIVERSAL_VALIDATION_FONT_PREFLIGHT");
            return result.exitCode() == 0 && result.output().toLowerCase(java.util.Locale.ROOT)
                    .contains(family.toLowerCase(java.util.Locale.ROOT));
        } catch (Exception ignored) {
            return false;
        }
    }

    private StepExecution validateProfile(Profile profile, Path snapshotRoot) throws Exception {
        boolean hasEnvironment = profile.steps().stream()
                .anyMatch(step -> step.kind() == StepKind.ENVIRONMENT_PREFLIGHT);
        boolean hasInventory = profile.steps().stream().anyMatch(step -> step.kind() == StepKind.INVENTORY);
        boolean hasEvidence = profile.steps().stream()
                .anyMatch(step -> step.kind() == StepKind.EVIDENCE_VERIFICATION);
        Set<VerificationGroup> groups = profile.steps().stream()
                .map(step -> step.kind().group()).collect(java.util.stream.Collectors.toSet());
        Set<StepKind> kinds = profile.steps().stream()
                .map(Step::kind).collect(java.util.stream.Collectors.toSet());
        List<StepKind> requiredFunctionalKinds = List.of(
                StepKind.NEGATIVE_TEST, StepKind.RETRY_TEST, StepKind.BLOCKING_TEST);
        List<StepKind> requiredE2eKinds = List.of(
                StepKind.E2E_REQUEST_FLOW, StepKind.E2E_RENDER_OR_PRODUCE,
                StepKind.E2E_ARTIFACT_READBACK, StepKind.E2E_TESTER_CHECK,
                StepKind.E2E_AUDIT_CHECK, StepKind.E2E_EXPOSURE_DECISION,
                StepKind.WORKFLOW_LINEAGE);
        List<StepKind> requiredRecoveryKinds = List.of(
                StepKind.INTERRUPTION_TEST, StepKind.RESUME_TEST,
                StepKind.ROLLBACK_TEST, StepKind.RERUN_TEST);
        Set<VerificationGroup> missingGroups = new LinkedHashSet<>(List.of(VerificationGroup.values()));
        missingGroups.removeAll(groups);
        Set<StepKind> missingFunctionalKinds = new LinkedHashSet<>(requiredFunctionalKinds);
        missingFunctionalKinds.removeAll(kinds);
        Set<StepKind> missingE2eKinds = new LinkedHashSet<>(requiredE2eKinds);
        missingE2eKinds.removeAll(kinds);
        Set<StepKind> missingRecoveryKinds = new LinkedHashSet<>(requiredRecoveryKinds);
        missingRecoveryKinds.removeAll(kinds);
        List<String> prohibited = profile.steps().stream().filter(Step::executable)
                .filter(step -> step.command().contains("-c") || step.command().contains("--command"))
                .map(Step::stepId).toList();
        List<String> unsupported = profile.steps().stream().filter(Step::executable)
                .filter(step -> !SandboxedValidationStepExecutor.supportsCommand(step))
                .map(Step::stepId).toList();
        Map<String, Object> workflowInventory = StaticWorkflowInventory.detect(snapshotRoot);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) workflowInventory.get("candidates");
        Set<String> discoveredRoles = candidates.stream()
                .flatMap(candidate -> ((List<?>) candidate.get("role_hints")).stream())
                .map(Object::toString).collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new));
        Set<StepKind> executableKinds = profile.steps().stream().filter(Step::executable)
                .map(Step::kind).collect(java.util.stream.Collectors.toSet());
        Map<String, Set<StepKind>> roleCoverage = Map.of(
                "TEST_OR_VALIDATE", Set.of(StepKind.UNIT_TEST, StepKind.BUILD),
                "PRODUCE_OR_RENDER", Set.of(StepKind.E2E_RENDER_OR_PRODUCE),
                "ARTIFACT_READBACK", Set.of(StepKind.E2E_ARTIFACT_READBACK),
                "AUDIT", Set.of(StepKind.E2E_AUDIT_CHECK),
                "GATE_OR_PERMIT", Set.of(StepKind.E2E_REQUEST_FLOW, StepKind.BLOCKING_TEST),
                "EXPOSURE_OR_RELEASE", Set.of(StepKind.E2E_EXPOSURE_DECISION),
                "RECOVERY", Set.of(StepKind.INTERRUPTION_TEST, StepKind.RESUME_TEST,
                        StepKind.ROLLBACK_TEST, StepKind.RERUN_TEST));
        List<String> unmappedDiscoveredRoles = discoveredRoles.stream()
                .filter(roleCoverage::containsKey)
                .filter(role -> java.util.Collections.disjoint(roleCoverage.get(role), executableKinds))
                .toList();
        boolean valid = hasEnvironment && hasInventory && hasEvidence
                && missingGroups.isEmpty() && missingFunctionalKinds.isEmpty()
                && missingE2eKinds.isEmpty() && missingRecoveryKinds.isEmpty()
                && prohibited.isEmpty() && unsupported.isEmpty();
        String report = "environment=" + hasEnvironment + "\ninventory=" + hasInventory
                + "\nevidence=" + hasEvidence + "\nmissing_groups=" + missingGroups
                + "\nmissing_functional_kinds=" + missingFunctionalKinds
                + "\nmissing_e2e_kinds=" + missingE2eKinds
                + "\nmissing_recovery_kinds=" + missingRecoveryKinds
                + "\nprohibited_inline_shell=" + prohibited + "\nunsupported_commands=" + unsupported;
        report += "\nworkflow_candidate_count=" + workflowInventory.get("candidate_count")
                + "\ndiscovered_workflow_roles=" + discoveredRoles
                + "\nexecutable_step_kinds=" + executableKinds.stream().map(Enum::name).sorted().toList()
                + "\nunmapped_discovered_roles=" + unmappedDiscoveredRoles
                + "\nworkflow_execution_readiness="
                + (unmappedDiscoveredRoles.isEmpty() ? "PROFILE_MAPPED" : "REVIEW_REQUIRED_NOT_EXECUTABLE");
        return new StepExecution(valid ? Outcome.PASS_NONFINAL : Outcome.FAIL, valid ? 0 : 1,
                report, false, valid ? "VALIDATOR_PROFILE_COVERAGE_VALID" : "VALIDATOR_PROFILE_COVERAGE_INVALID");
    }

    private StepExecution validateStructureInventory(Path snapshotRoot) throws Exception {
        Map<String, List<String>> signals = new LinkedHashMap<>();
        signals.put("stages", new ArrayList<>());
        signals.put("flags", new ArrayList<>());
        signals.put("gates", new ArrayList<>());
        signals.put("roles", new ArrayList<>());
        signals.put("registries", new ArrayList<>());
        signals.put("traceability", new ArrayList<>());
        Map<String, List<String>> needles = Map.of(
                "stages", List.of("stage", "workflow", "pipeline"),
                "flags", List.of("flag", "feature-toggle", "feature_toggle"),
                "gates", List.of("gate", "policy", "approval"),
                "roles", List.of("role", "rbac", "permission"),
                "registries", List.of("registry", "catalog"),
                "traceability", List.of("trace", "receipt", "evidence", "audit", "manifest"));
        int fileCount = 0;
        try (var paths = Files.walk(snapshotRoot)) {
            for (Path path : paths.filter(value -> Files.isRegularFile(
                    value, java.nio.file.LinkOption.NOFOLLOW_LINKS)).sorted().toList()) {
                fileCount++;
                String relative = snapshotRoot.relativize(path).toString().replace('\\', '/');
                String searchable = relative.toLowerCase(java.util.Locale.ROOT);
                for (var category : needles.entrySet()) {
                    if (category.getValue().stream().anyMatch(searchable::contains)
                            && signals.get(category.getKey()).size() < 100) {
                        signals.get(category.getKey()).add(relative);
                    }
                }
            }
        }
        List<String> absent = signals.entrySet().stream().filter(entry -> entry.getValue().isEmpty())
                .map(Map.Entry::getKey).toList();
        Map<String, Object> workflowInventory = StaticWorkflowInventory.detect(snapshotRoot);
        String report = "file_count=" + fileCount + "\nstructure_signals=" + signals
                + "\nabsent_optional_signal_categories=" + absent
                + "\nworkflow_inventory=" + mapper.writeValueAsString(workflowInventory);
        return new StepExecution(Outcome.PASS_NONFINAL, 0, report, false,
                "SOURCE_SNAPSHOT_AND_STRUCTURE_SIGNALS_INVENTORIED");
    }

    static StepExecution validateEvidence(
            List<StepResult> results, Path logRoot, String expectedEnvironmentSha256) {
        Path trustedLogRoot = logRoot.toAbsolutePath().normalize();
        List<String> invalid = new ArrayList<>();
        for (StepResult result : results) {
            if (result.outcome() != Outcome.PASS_NONFINAL) continue;
            String invalidReason = invalidPassEvidence(
                    result, trustedLogRoot, expectedEnvironmentSha256);
            if (invalidReason != null) invalid.add(result.stepId() + ":" + invalidReason);
        }
        String report = "prior_step_count=" + results.size() + "\ninvalid_pass_evidence=" + invalid;
        return new StepExecution(invalid.isEmpty() ? Outcome.PASS_NONFINAL : Outcome.FAIL,
                invalid.isEmpty() ? 0 : 1, report, false,
                invalid.isEmpty() ? "PASS_EVIDENCE_INTEGRITY_VERIFIED" : "PASS_EVIDENCE_INTEGRITY_INVALID");
    }

    private static String invalidPassEvidence(
            StepResult result, Path logRoot, String expectedEnvironmentSha256) {
        try {
            if (result.outputSha256() == null || !result.outputSha256().matches("[0-9a-f]{64}")) {
                return "OUTPUT_SHA256_INVALID";
            }
            if (result.environmentSha256() == null
                    || !result.environmentSha256().equals(expectedEnvironmentSha256)) {
                return "ENVIRONMENT_SHA256_MISMATCH";
            }
            if (result.logFile() == null || result.logFile().isBlank()) return "LOG_FILE_MISSING";
            Path log = Path.of(result.logFile()).toAbsolutePath().normalize();
            if (!log.startsWith(logRoot) || Files.isSymbolicLink(log)
                    || !Files.isRegularFile(log, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return "LOG_FILE_UNTRUSTED_OR_MISSING";
            }
            if (!Hashing.file(log).equals(result.outputSha256())) return "LOG_SHA256_MISMATCH";
            if (result.reason() == null || result.reason().isBlank()
                    || result.startedAt() == null || result.completedAt() == null
                    || result.completedAt().isBefore(result.startedAt())) {
                return "RECEIPT_METADATA_INVALID";
            }
            return null;
        } catch (Exception error) {
            return "EVIDENCE_READ_ERROR:" + error.getClass().getSimpleName();
        }
    }

    private static String environmentDescription() {
        return String.join("\n", System.getProperty("os.name", "unknown"),
                System.getProperty("os.version", "unknown"), System.getProperty("os.arch", "unknown"),
                System.getProperty("java.vendor", "unknown"), System.getProperty("java.version", "unknown"));
    }

    private static Path executablePath(String executable) {
        if (executable == null || executable.isBlank() || !Path.of(executable).getFileName().toString().equals(executable)) {
            return null;
        }
        for (Path directory : TRUSTED_EXECUTABLE_DIRECTORIES) {
            Path candidate = directory.resolve(executable).normalize();
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                try { return candidate.toRealPath(); }
                catch (Exception ignored) { /* continue searching */ }
            }
        }
        return null;
    }

    private StepExecution validateOpenApi(Path root, Step step) throws Exception {
        List<Path> contracts = StandardValidationPackSupport.findOpenApiContracts(root);
        int index = openApiContractIndex(step.stepId());
        if (index < 0 || index >= contracts.size()) {
            return new StepExecution(Outcome.FAIL, 1, "step=" + step.stepId(), false,
                    "OPENAPI_PROFILE_CONTRACT_INDEX_INVALID");
        }
        Path contract = contracts.get(index);
        if (Files.size(contract) > MAX_OPENAPI_CONTRACT_BYTES) {
            return new StepExecution(Outcome.FAIL, 1, "contract=" + contract.getFileName(), false,
                    "OPENAPI_CONTRACT_TOO_LARGE");
        }
        JsonNode node = contract.getFileName().toString().endsWith(".json")
                ? mapper.readTree(contract.toFile()) : yamlMapper.readTree(contract.toFile());
        List<String> errors = new ArrayList<>();
        List<String> limitations = new ArrayList<>();
        String version = node.path("openapi").asText();
        if (!version.matches("3\\.(?:0|1)\\.[0-9]+")) errors.add("OPENAPI_VERSION_UNSUPPORTED_OR_MISSING");
        if (!node.path("info").isObject()
                || node.path("info").path("title").asText().isBlank()
                || node.path("info").path("version").asText().isBlank()) {
            errors.add("OPENAPI_INFO_REQUIRED_FIELDS_MISSING");
        }
        JsonNode paths = node.path("paths");
        if (!paths.isObject() || paths.isEmpty()) errors.add("OPENAPI_PATHS_EMPTY_OR_INVALID");
        Set<String> operationIds = new LinkedHashSet<>();
        int[] operationCount = {0};
        if (paths.isObject()) paths.fields().forEachRemaining(path -> {
            if (!path.getKey().startsWith("/")) errors.add("OPENAPI_PATH_INVALID:" + path.getKey());
            if (!path.getValue().isObject()) {
                errors.add("OPENAPI_PATH_ITEM_INVALID:" + path.getKey());
                return;
            }
            path.getValue().fields().forEachRemaining(operation -> {
                if (!Set.of("get", "put", "post", "delete", "patch", "options", "head", "trace")
                        .contains(operation.getKey())) return;
                operationCount[0]++;
                JsonNode value = operation.getValue();
                String operationId = value.path("operationId").asText();
                if (operationId.isBlank()) {
                    errors.add("OPENAPI_OPERATION_ID_MISSING:" + operation.getKey() + ":" + path.getKey());
                } else if (!operationIds.add(operationId)) {
                    errors.add("OPENAPI_OPERATION_ID_DUPLICATED:" + operationId);
                }
                if (!value.path("responses").isObject() || value.path("responses").isEmpty()) {
                    errors.add("OPENAPI_RESPONSES_MISSING:" + operation.getKey() + ":" + path.getKey());
                }
            });
        });
        inspectReferences(node, node, errors, limitations);
        String report = "contract=" + root.relativize(contract).toString().replace('\\', '/')
                + "\nopenapi=" + version + "\npath_count=" + paths.size()
                + "\noperation_count=" + operationCount[0] + "\nerrors=" + errors
                + "\nlimitations=" + limitations;
        if (!errors.isEmpty()) return new StepExecution(Outcome.FAIL, 1, report, false, "OPENAPI_CONTRACT_INVALID");
        if (!limitations.isEmpty()) return new StepExecution(
                Outcome.INCONCLUSIVE, 0, report, false, "OPENAPI_EXTERNAL_REFERENCES_NOT_RESOLVED");
        return new StepExecution(Outcome.PASS_NONFINAL, 0, report, false, "OPENAPI_CONTRACT_VALID");
    }

    private static int openApiContractIndex(String stepId) {
        if ("openapi.contract".equals(stepId)) return 0;
        if (stepId != null && stepId.startsWith("openapi.contract-")) {
            try { return Integer.parseInt(stepId.substring("openapi.contract-".length())) - 1; }
            catch (NumberFormatException ignored) { return -1; }
        }
        return -1;
    }

    private static void inspectReferences(JsonNode root, JsonNode current,
            List<String> errors, List<String> limitations) {
        if (current.isObject()) {
            JsonNode reference = current.get("$ref");
            if (reference != null && reference.isTextual()) {
                String value = reference.asText();
                if (value.startsWith("#/")) {
                    if (root.at(value.substring(1)).isMissingNode()) errors.add("OPENAPI_LOCAL_REF_MISSING:" + value);
                } else {
                    limitations.add("OPENAPI_EXTERNAL_REF_NOT_RESOLVED:" + value);
                }
            }
            current.elements().forEachRemaining(child -> inspectReferences(root, child, errors, limitations));
        } else if (current.isArray()) {
            current.elements().forEachRemaining(child -> inspectReferences(root, child, errors, limitations));
        }
    }

    private StepExecution validateMigrations(Path root) throws Exception {
        Path directory = StandardValidationPackSupport.findMigrationDirectory(root);
        if (directory == null) return new StepExecution(Outcome.NOT_RUN, -1, "", false, "MIGRATION_ROOT_NOT_FOUND");
        List<Path> scripts;
        try (var stream = Files.walk(directory)) {
            scripts = stream.filter(path -> Files.isRegularFile(path) && !Files.isSymbolicLink(path))
                    .filter(path -> path.getFileName().toString().endsWith(".sql"))
                    .sorted(Comparator.comparing(Path::toString)).toList();
        }
        if (scripts.isEmpty()) return new StepExecution(Outcome.FAIL, 1, "", false, "MIGRATION_SQL_NOT_FOUND");
        String inventory = scripts.stream().map(path -> root.relativize(path).toString().replace('\\', '/'))
                .reduce("", (left, right) -> left + right + "\n");
        return new StepExecution(Outcome.PASS_NONFINAL, 0, inventory, false, "MIGRATION_STATIC_INVENTORY_VALID");
    }

    private static void atomicWrite(Path target, byte[] bytes) throws Exception {
        Path temporary = Files.createTempFile(target.getParent(), ".universal-validation-", ".tmp");
        try {
            Files.write(temporary, bytes);
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Path requireRunRoot(Path sourceRoot, Path runRoot) throws Exception {
        if (runRoot == null) throw new IllegalArgumentException("VALIDATION_RUN_ROOT_REQUIRED");
        Path source = sourceRoot.toAbsolutePath().normalize();
        Path root = runRoot.toAbsolutePath().normalize();
        if (root.equals(root.getRoot()) || root.startsWith(source) || source.startsWith(root)) {
            throw new IllegalArgumentException("VALIDATION_RUN_ROOT_OVERLAPS_SOURCE");
        }
        for (Path current = root; current != null; current = current.getParent()) {
            if (Files.exists(current, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException("VALIDATION_RUN_ROOT_SYMLINK_FORBIDDEN");
            }
        }
        if (Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalArgumentException("VALIDATION_RUN_ROOT_INVALID");
            }
            try (var entries = Files.list(root)) {
                if (entries.findAny().isPresent()) {
                    throw new IllegalArgumentException("VALIDATION_RUN_ROOT_NOT_EMPTY");
                }
            }
        }
        return root;
    }
}
