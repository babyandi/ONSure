package io.onsure.platform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.onsure.platform.ValidationModel.ValidationTarget;
import java.io.InputStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Registers external source read-only and validates only an isolated bounded snapshot. */
final class LocalProgramManagementService {
    static final String CONTRACT = "ONSURE_READ_ONLY_PROGRAM_VALIDATION_V1";
    private static final long MAX_SOURCE_BYTES = 512L * 1024L * 1024L;
    private static final long MAX_SOURCE_FILES = 50_000L;
    private static final Set<String> EXCLUDED_SEGMENTS = Set.of(
            ".git", ".onsure", ".venv", "venv", ".pytest_cache", "target", "node_modules",
            "__pycache__", "backups", "logs", "run");
    private static final DateTimeFormatter RUN_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    private final Path workspaceRoot;
    private final Map<String, String> environment;

    LocalProgramManagementService(Path workspaceRoot) {
        this(workspaceRoot, System.getenv());
    }

    LocalProgramManagementService(Path workspaceRoot, Map<String, String> environment) {
        this.workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        this.environment = Map.copyOf(environment == null ? Map.of() : environment);
    }

    String currentSourceDigest(Path source) throws Exception {
        return inclusiveTreeDigest(sourceRoot(source.toString())).digest();
    }

    Map<String, Object> register(JsonNode request) throws Exception {
        String workspaceId = id(request, "workspace_id");
        String workspaceName = text(request, "workspace_name", 200);
        String projectId = id(request, "project_id");
        String projectName = text(request, "project_name", 200);
        String targetId = id(request, "target_id");
        String targetName = text(request, "target_name", 200);
        String targetType = text(request, "target_type", 64);
        Path sourceRoot = sourceRoot(request.path("source_root").asText());
        String sourceDigest = inclusiveTreeDigest(sourceRoot).digest();
        String requestedClassification = request.path("target_classification").asText("AUTO");
        TargetProvenanceService provenanceService = new TargetProvenanceService(workspaceRoot);
        Map<String, Object> observedProvenance = provenanceService.capture(
                sourceRoot, sourceDigest, requestedClassification);
        ProductCatalog catalog = catalog();
        boolean workspaceCreated;
        try {
            catalog.registerWorkspace(new ProductCatalog.Workspace(workspaceId, workspaceName, Instant.now()));
            workspaceCreated = true;
        } catch (IllegalArgumentException exists) {
            if (!"WORKSPACE_EXISTS".equals(exists.getMessage())) throw exists;
            workspaceCreated = false;
        }
        boolean projectCreated;
        try {
            catalog.registerProject(new ProductCatalog.Project(projectId, workspaceId, projectName, Instant.now()));
            projectCreated = true;
        } catch (IllegalArgumentException exists) {
            if (!"PROJECT_EXISTS".equals(exists.getMessage())) throw exists;
            projectCreated = false;
        }
        boolean targetCreated;
        boolean sourceReferenceDrift = false;
        try {
            ValidationTarget target = new ValidationTarget(
                    targetId, targetName, ValidationModel.TargetType.valueOf(targetType), sourceRoot,
                    "sha256:" + sourceDigest, GenericManifestTargetAdapter.ID,
                    "ONSURE_DEFAULT_POLICY_V1", "REGISTERED_REVIEWED");
            catalog.registerTarget(new ProductCatalog.RegisteredTarget(projectId, target, Instant.now()));
            targetCreated = true;
        } catch (IllegalArgumentException exists) {
            if (!"TARGET_EXISTS".equals(exists.getMessage())) throw exists;
            ProductCatalog.RegisteredTarget current = registered(projectId, targetId);
            if (!sourceRoot.equals(current.target().sourceRoot())) {
                throw new IllegalArgumentException("REGISTERED_TARGET_SOURCE_MISMATCH");
            }
            if (!targetName.equals(current.target().targetName())
                    || !targetType.equals(current.target().targetType().name())) {
                throw new IllegalArgumentException("REGISTERED_TARGET_IDENTITY_MISMATCH");
            }
            sourceReferenceDrift = !("sha256:" + sourceDigest)
                    .equals(current.target().immutableSourceReference());
            targetCreated = false;
        }
        Map<String, Object> targetProvenance;
        if (targetCreated) {
            provenanceService.persist(targetId, observedProvenance);
            targetProvenance = observedProvenance;
        } else {
            try {
                targetProvenance = provenanceService.load(targetId);
            } catch (IllegalArgumentException missing) {
                if (!"TARGET_PROVENANCE_NOT_FOUND".equals(missing.getMessage())) throw missing;
                provenanceService.persist(targetId, observedProvenance);
                targetProvenance = observedProvenance;
            }
        }
        boolean provenanceBindingDrift = !java.util.Objects.equals(
                targetProvenance.get("provenance_sha256"), observedProvenance.get("provenance_sha256"));
        return Map.ofEntries(
                Map.entry("contract", CONTRACT), Map.entry("workspace_id", workspaceId),
                Map.entry("project_id", projectId), Map.entry("target_id", targetId),
                Map.entry("source_root", sourceRoot.toString()), Map.entry("observed_source_sha256", sourceDigest),
                Map.entry("read_only_registration", true), Map.entry("workspace_created", workspaceCreated),
                Map.entry("project_created", projectCreated), Map.entry("target_created", targetCreated),
                Map.entry("source_reference_drift", sourceReferenceDrift),
                Map.entry("target_provenance", targetProvenance),
                Map.entry("provenance_binding_drift", provenanceBindingDrift),
                Map.entry("real_target_universality_eligible",
                        targetProvenance.get("real_target_universality_eligible")),
                Map.entry("final_claim_allowed", false));
    }

    Map<String, Object> validate(JsonNode request) throws Exception {
        String projectId = id(request, "project_id");
        String targetId = id(request, "target_id");
        String profile = request.path("profile").asText("INSPECT_ONLY");
        if (!Set.of("INSPECT_ONLY", "MAVEN_STANDARD", "UNIVERSAL").contains(profile)) {
            throw new IllegalArgumentException("PROGRAM_VALIDATION_PROFILE_INVALID");
        }
        if (!"UNIVERSAL".equals(profile)) {
            if (request.hasNonNull("environment_profile_file")
                    && !request.path("environment_profile_file").asText("").isBlank()) {
                throw new IllegalArgumentException("ENVIRONMENT_PROFILE_REQUIRES_UNIVERSAL_VALIDATION");
            }
            if (request.hasNonNull("execution_profile_file")
                    && !request.path("execution_profile_file").asText("").isBlank()) {
                throw new IllegalArgumentException("EXECUTION_PROFILE_REQUIRES_UNIVERSAL_VALIDATION");
            }
        }
        ProductCatalog.RegisteredTarget registered = registered(projectId, targetId);
        ValidationTarget target = registered.target();
        Path source = sourceRoot(target.sourceRoot().toString());
        TreeObservation before = inclusiveTreeDigest(source);
        String runId = "readonly-" + RUN_TIME.format(Instant.now()) + "-" + UUID.randomUUID();
        Path runRoot = workspaceRoot.resolve(".onsure/validation-data").resolve(targetId).resolve(runId).normalize();
        if (!runRoot.startsWith(workspaceRoot)) throw new IllegalStateException("PROGRAM_RUN_ROOT_INVALID");
        if ("UNIVERSAL".equals(profile)) {
            return validateUniversal(request, projectId, targetId, target, source, before, runId, runRoot);
        }
        Files.createDirectories(runRoot);

        List<Map<String, Object>> commands = new ArrayList<>();
        Path sandbox = workspaceRoot.resolve(".onsure/validation-sandboxes").resolve(runId).normalize();
        try {
            if ("MAVEN_STANDARD".equals(profile)) {
                copySnapshot(source, sandbox);
                commands.add(runCommand(sandbox, "CANONICAL_CLEAN_VERIFY",
                        List.of("mvn", "-B", "-ntp", "-q", "clean", "verify"), Duration.ofMinutes(20)));
                if (Files.isRegularFile(sandbox.resolve("pom-modular.xml"))) {
                    commands.add(runCommand(sandbox, "MODULAR_CLEAN_PACKAGE",
                            List.of("mvn", "-B", "-ntp", "-q", "-f", "pom-modular.xml", "clean", "package"),
                            Duration.ofMinutes(20)));
                }
                if (Files.isDirectory(sandbox.resolve("tests"))) {
                    commands.add(runCommand(sandbox, "PYTHON_REGRESSION",
                            List.of("python3", "-m", "unittest", "discover", "-s", "tests", "-p", "test_*.py"),
                            Duration.ofMinutes(10)));
                }
                if (Files.isRegularFile(sandbox.resolve("scripts/onsure_java_api_baseline.py"))) {
                    commands.add(runCommand(sandbox, "PUBLIC_API_BASELINE",
                            List.of("python3", "scripts/onsure_java_api_baseline.py", "validate"), Duration.ofMinutes(5)));
                }
            }

            TreeObservation after = inclusiveTreeDigest(source);
            if (!before.digest().equals(after.digest()) || before.fileCount() != after.fileCount()
                    || before.byteCount() != after.byteCount()) {
                throw new IllegalStateException("READ_ONLY_SOURCE_CHANGED_DURING_VALIDATION");
            }
            SourceAnalysis analysis = analyze(source);
            boolean sourceReferenceMatches = ("sha256:" + before.digest())
                    .equals(target.immutableSourceReference());
            List<Map<String, Object>> findings = findings(source, analysis, commands, sourceReferenceMatches);
            List<Map<String, Object>> evidence = evidence(before, analysis, commands, profile);
            List<Map<String, Object>> remediation = remediation(findings);
            String decision = findings.isEmpty() ? "PASS_NONFINAL" : "HOLD";
            Map<String, Object> report = new LinkedHashMap<>();
            report.put("contract", CONTRACT);
            report.put("reportId", "report-" + runId);
            report.put("jobId", runId);
            report.put("projectId", projectId);
            report.put("targetId", targetId);
            report.put("targetName", target.targetName());
            report.put("targetType", target.targetType().name());
            report.put("decision", decision);
            report.put("generatedAt", Instant.now().toString());
            report.put("profile", profile);
            report.put("sourceDigestBefore", before.digest());
            report.put("sourceDigestAfter", after.digest());
            report.put("sourceMutationDetected", false);
            report.put("findings", findings);
            report.put("commands", commands);
            report.put("summary", Map.of(
                    "pom_count", analysis.pomCount(), "module_count", analysis.moduleCount(),
                    "java_main_file_count", analysis.javaMainCount(), "java_test_file_count", analysis.javaTestCount(),
                    "public_type_candidate_count", analysis.publicTypeCount(), "git_dirty_entry_count", analysis.gitDirtyCount(),
                    "license_present", analysis.licensePresent(), "source_reference_matches", sourceReferenceMatches,
                    "evidence_count", evidence.size()));
            report.put("assurance_class", "SELF_VALIDATION_NONFINAL");
            report.put("independent_otester", "NOT_RUN");
            report.put("independent_oaudit", "NOT_RUN");
            report.put("final_claim_allowed", false);
            write(runRoot.resolve("validation-report.json"), report);
            write(runRoot.resolve("evidence.json"), evidence);
            write(runRoot.resolve("remediation-plans.json"), remediation);
            return Map.ofEntries(
                    Map.entry("contract", CONTRACT), Map.entry("run_id", runId),
                    Map.entry("run_root", runRoot.toString()), Map.entry("decision", decision),
                    Map.entry("finding_count", findings.size()), Map.entry("evidence_count", evidence.size()),
                    Map.entry("improvement_candidate_count", remediation.size()),
                    Map.entry("source_mutation_detected", false), Map.entry("final_claim_allowed", false));
        } finally {
            deleteSandbox(sandbox);
        }
    }

    Map<String, Object> understand(JsonNode request) throws Exception {
        String projectId = id(request, "project_id");
        String targetId = id(request, "target_id");
        ProductCatalog.RegisteredTarget registered = registered(projectId, targetId);
        ValidationTarget target = registered.target();
        Path source = sourceRoot(target.sourceRoot().toString());
        TreeObservation before = inclusiveTreeDigest(source);
        if (!("sha256:" + before.digest()).equals(target.immutableSourceReference())) {
            throw new IllegalArgumentException("PROGRAM_SOURCE_REFERENCE_DRIFT");
        }
        Map<String, Object> targetProvenance = currentTargetProvenance(
                targetId, source, before.digest());
        Path output = workspaceRoot.resolve(".onsure/program-understanding")
                .resolve(targetId).resolve("program-profile.json").normalize();
        if (!output.startsWith(workspaceRoot)) throw new IllegalStateException("PROGRAM_UNDERSTANDING_OUTPUT_INVALID");
        Map<String, Object> profile = new ProgramLearningService().learn(
                source, projectId, targetId, output, targetProvenance);
        TreeObservation after = inclusiveTreeDigest(source);
        if (!before.equals(after)) throw new IllegalStateException("READ_ONLY_SOURCE_CHANGED_DURING_UNDERSTANDING");
        @SuppressWarnings("unchecked")
        Map<String, Object> understanding = (Map<String, Object>) profile.get("program_understanding");
        @SuppressWarnings("unchecked")
        Map<String, Object> semanticHypotheses =
                (Map<String, Object>) profile.get("business_semantic_hypotheses");
        return Map.ofEntries(
                Map.entry("contract", ProgramUnderstandingEngine.CONTRACT),
                Map.entry("project_id", projectId), Map.entry("target_id", targetId),
                Map.entry("profile_id", profile.get("profile_id")),
                Map.entry("profile_file", output.toString()),
                Map.entry("profile_file_sha256", Hashing.file(output)),
                Map.entry("source_sha256", before.digest()),
                Map.entry("program_understanding", understanding),
                Map.entry("business_semantic_hypotheses", semanticHypotheses),
                Map.entry("target_provenance", targetProvenance),
                Map.entry("real_target_universality_eligible",
                        targetProvenance.get("real_target_universality_eligible")),
                Map.entry("source_mutation_detected", false),
                Map.entry("automatic_execution", "NOT_RUN_REVIEW_REQUIRED"),
                Map.entry("final_claim_allowed", false));
    }

    Map<String, Object> reviewUnderstanding(JsonNode request) throws Exception {
        String projectId = id(request, "project_id");
        String targetId = id(request, "target_id");
        String expectedProfileSha256 = request.path("profile_file_sha256").asText("");
        if (!expectedProfileSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("PROGRAM_UNDERSTANDING_PROFILE_DIGEST_INVALID");
        }
        ProductCatalog.RegisteredTarget registered = registered(projectId, targetId);
        Path source = sourceRoot(registered.target().sourceRoot().toString());
        TreeObservation sourceObservation = inclusiveTreeDigest(source);
        if (!("sha256:" + sourceObservation.digest()).equals(registered.target().immutableSourceReference())) {
            throw new IllegalArgumentException("PROGRAM_SOURCE_REFERENCE_DRIFT");
        }
        Path reviewRoot = workspaceRoot.resolve(".onsure/program-understanding").resolve(targetId).normalize();
        Path profileFile = reviewRoot.resolve("program-profile.json").normalize();
        if (!profileFile.startsWith(workspaceRoot) || !Files.isRegularFile(profileFile, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(profileFile)) {
            throw new IllegalArgumentException("PROGRAM_UNDERSTANDING_PROFILE_NOT_FOUND");
        }
        String actualProfileSha256 = Hashing.file(profileFile);
        if (!actualProfileSha256.equals(expectedProfileSha256)) {
            throw new IllegalArgumentException("PROGRAM_UNDERSTANDING_PROFILE_DIGEST_MISMATCH");
        }
        JsonNode profile = mapper.readTree(profileFile.toFile());
        if (!ProgramLearningService.CONTRACT.equals(profile.path("contract").asText())
                || !projectId.equals(profile.path("project_id").asText())
                || !targetId.equals(profile.path("program_id").asText())
                || !sourceObservation.digest().equals(profile.path("source_baseline").path("source_tree_sha256").asText())) {
            throw new IllegalArgumentException("PROGRAM_UNDERSTANDING_PROFILE_BINDING_INVALID");
        }
        JsonNode understanding = profile.path("program_understanding");
        if (!ProgramUnderstandingEngine.CONTRACT.equals(understanding.path("contract").asText())) {
            throw new IllegalArgumentException("PROGRAM_UNDERSTANDING_CANDIDATE_INVALID");
        }
        Map<String, Boolean> blocking = new java.util.TreeMap<>();
        understanding.path("minimal_questions").forEach(question -> blocking.put(
                question.path("question_id").asText(), question.path("blocking_before_execution").asBoolean(true)));
        JsonNode answersNode = request.path("answers");
        if (!answersNode.isArray()) throw new IllegalArgumentException("PROGRAM_UNDERSTANDING_ANSWERS_REQUIRED");
        Map<String, Map<String, Object>> answers = new java.util.TreeMap<>();
        for (JsonNode answer : answersNode) {
            String questionId = answer.path("question_id").asText("");
            if (!blocking.containsKey(questionId)) throw new IllegalArgumentException("PROGRAM_UNDERSTANDING_ANSWER_UNKNOWN");
            String answerState = answer.path("answer_state").asText("");
            if (!Set.of("CONFIRMED", "UNAVAILABLE", "REJECTED").contains(answerState)) {
                throw new IllegalArgumentException("PROGRAM_UNDERSTANDING_ANSWER_STATE_INVALID");
            }
            String referenceId = answer.path("evidence_reference_id").asText("");
            if ("CONFIRMED".equals(answerState)
                    && !referenceId.matches("[A-Za-z0-9._:/-]{1,256}")) {
                throw new IllegalArgumentException("PROGRAM_UNDERSTANDING_ANSWER_REFERENCE_REQUIRED");
            }
            if (!referenceId.isEmpty() && !referenceId.matches("[A-Za-z0-9._:/-]{1,256}")) {
                throw new IllegalArgumentException("PROGRAM_UNDERSTANDING_ANSWER_REFERENCE_INVALID");
            }
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("question_id", questionId);
            value.put("answer_state", answerState);
            if (!referenceId.isEmpty()) value.put("evidence_reference_id", referenceId);
            value.put("secret_value_accepted", false);
            if (answers.put(questionId, Map.copyOf(value)) != null) {
                throw new IllegalArgumentException("PROGRAM_UNDERSTANDING_ANSWER_DUPLICATED");
            }
        }
        List<String> unresolved = blocking.entrySet().stream()
                .filter(entry -> entry.getValue() && !"CONFIRMED".equals(
                        answers.getOrDefault(entry.getKey(), Map.of()).get("answer_state")))
                .map(Map.Entry::getKey).toList();
        String reviewState = unresolved.isEmpty()
                ? "READY_FOR_SEPARATE_APPROVAL" : "HOLD_REVIEW_INCOMPLETE";
        Map<String, Object> review = new LinkedHashMap<>();
        review.put("contract", "ONSURE_PROGRAM_UNDERSTANDING_REVIEW_V1");
        review.put("project_id", projectId);
        review.put("target_id", targetId);
        review.put("source_sha256", sourceObservation.digest());
        review.put("profile_file_sha256", actualProfileSha256);
        review.put("answers", List.copyOf(answers.values()));
        review.put("unresolved_blocking_questions", unresolved);
        review.put("review_state", reviewState);
        review.put("reviewed_e2e_plan_draft", mapper.convertValue(
                understanding.path("e2e_plan_candidates"), List.class));
        review.put("reviewed_api_lifecycle_candidates", mapper.convertValue(
                understanding.path("api_lifecycle_candidates"), List.class));
        review.put("reviewed_business_semantic_hypotheses", mapper.convertValue(
                profile.path("business_semantic_hypotheses"), Map.class));
        review.put("approval_state", "NOT_RUN");
        review.put("execution_state", "NOT_RUN");
        review.put("secret_values_accepted", false);
        review.put("customer_data_allowed", false);
        review.put("destructive_action_allowed", false);
        review.put("score_eligible", false);
        review.put("final_claim_allowed", false);
        review.put("review_sha256", Hashing.sha256(mapper.writeValueAsBytes(review)));
        Path output = reviewRoot.resolve("review.json").normalize();
        if (!sourceObservation.equals(inclusiveTreeDigest(source))) {
            throw new IllegalStateException("READ_ONLY_SOURCE_CHANGED_DURING_UNDERSTANDING_REVIEW");
        }
        write(output, review);
        return Map.copyOf(review);
    }

    private Map<String, Object> validateUniversal(
            JsonNode request, String projectId, String targetId, ValidationTarget target,
            Path source, TreeObservation before, String runId, Path runRoot) throws Exception {
        boolean sourceReferenceMatches = ("sha256:" + before.digest())
                .equals(target.immutableSourceReference());
        if (!sourceReferenceMatches) {
            throw new IllegalArgumentException("PROGRAM_SOURCE_REFERENCE_DRIFT");
        }
        Map<String, Object> targetProvenance = targetProvenanceForRun(
                targetId, source, before.digest());
        Path environmentProfileFile = optionalWorkspaceFile(request, "environment_profile_file");
        EnvironmentRequirementProfile.Loaded environmentProfile = environmentProfileFile == null
                ? null : EnvironmentRequirementProfile.load(environmentProfileFile);
        Path executionProfileFile = optionalWorkspaceFile(request, "execution_profile_file");
        ReviewedExecutionProfile.Loaded executionProfile = executionProfileFile == null
                ? null : ReviewedExecutionProfile.load(executionProfileFile, source);
        List<UniversalValidationProfile.EnvironmentRequirement> requirements = environmentProfile == null
                ? List.of() : environmentProfile.requirements();
        StandardValidationProfileDetector detector = executionProfile == null
                ? new StandardValidationProfileDetector()
                : new StandardValidationProfileDetector(List.of(executionProfile.pack()));
        UniversalValidationProfile.Profile detected = detector.detect(
                targetId, source, requirements);
        UniversalValidationRunner.RunResult run = new UniversalValidationRunner().run(
                detected, runRoot, environmentProfile, executionProfile, targetProvenance);
        JsonNode receiptBody = mapper.readTree(run.receiptFile().toFile());
        JsonNode scorecard = receiptBody.path("scorecard");
        @SuppressWarnings("unchecked")
        Map<String, Object> runtimeTargetProvenance = mapper.convertValue(
                receiptBody.path("target_provenance"), Map.class);
        TreeObservation after = inclusiveTreeDigest(source);
        if (!before.digest().equals(after.digest()) || before.fileCount() != after.fileCount()
                || before.byteCount() != after.byteCount() || run.sourceMutationDetected()) {
            throw new IllegalStateException("READ_ONLY_SOURCE_CHANGED_DURING_VALIDATION");
        }
        List<Map<String, Object>> findings = universalFindings(run);
        List<Map<String, Object>> remediation = remediation(findings);
        boolean realTargetEvidenceEligible = receiptBody.path(
                "real_target_universality_evidence_eligible").asBoolean(false);
        List<Map<String, Object>> evidence = List.of(
                Map.of("evidence_id", "source-tree", "type", "SOURCE_DIGEST",
                        "sha256", before.digest(), "file_count", before.fileCount(),
                        "byte_count", before.byteCount(), "read_only", true),
                Map.of("evidence_id", "universal-receipt", "type", "UNIVERSAL_VALIDATION_RECEIPT",
                        "sha256", run.receiptSha256(), "path", run.receiptFile().toString(),
                        "overall_outcome", run.overallOutcome().name(), "final_claim_allowed", false),
                Map.ofEntries(
                        Map.entry("evidence_id", "target-provenance"),
                        Map.entry("type", "TARGET_PROVENANCE"),
                        Map.entry("sha256", runtimeTargetProvenance.get("provenance_sha256")),
                        Map.entry("target_classification", runtimeTargetProvenance.get("target_classification")),
                        Map.entry("snapshot_manifest_sha256",
                                runtimeTargetProvenance.get("snapshot_manifest_sha256")),
                        Map.entry("runtime_outcome", run.overallOutcome().name()),
                        Map.entry("real_target_universality_evidence_eligible",
                                realTargetEvidenceEligible),
                        Map.entry("provenance_alone_is_pass_evidence", false),
                        Map.entry("final_claim_allowed", false)));
        String decision = run.overallOutcome().name();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("contract", CONTRACT);
        report.put("reportId", "report-" + runId);
        report.put("jobId", runId);
        report.put("projectId", projectId);
        report.put("targetId", targetId);
        report.put("targetName", target.targetName());
        report.put("targetType", target.targetType().name());
        report.put("decision", decision);
        report.put("generatedAt", run.completedAt().toString());
        report.put("profile", "UNIVERSAL");
        report.put("sourceDigestBefore", before.digest());
        report.put("sourceDigestAfter", after.digest());
        report.put("sourceMutationDetected", false);
        report.put("sourceReferenceMatches", sourceReferenceMatches);
        report.put("snapshotSourceDigest", run.sourceDigest());
        report.put("snapshotDigest", run.snapshotDigest());
        report.put("targetProvenance", runtimeTargetProvenance);
        report.put("targetProvenanceSha256", runtimeTargetProvenance.get("provenance_sha256"));
        report.put("targetClassification", runtimeTargetProvenance.get("target_classification"));
        report.put("targetRepositoryCommit", runtimeTargetProvenance.get("repository_commit_sha"));
        report.put("targetSnapshotManifestSha256", runtimeTargetProvenance.get("snapshot_manifest_sha256"));
        report.put("realTargetUniversalityEvidenceEligible", realTargetEvidenceEligible);
        report.put("provenanceAloneIsPassEvidence", false);
        report.put("universalReceipt", run.receiptFile().toString());
        report.put("universalReceiptSha256", run.receiptSha256());
        report.put("phaseOutcomes", run.phaseOutcomes());
        report.put("verificationGroupOutcomes", run.groupOutcomes());
        report.put("scorecard", scorecard);
        report.put("findings", findings);
        report.put("summary", Map.of(
                "step_count", run.steps().size(),
                "pass_nonfinal_step_count", run.steps().stream()
                        .filter(step -> step.outcome() == UniversalValidationProfile.Outcome.PASS_NONFINAL).count(),
                "not_run_step_count", run.steps().stream()
                        .filter(step -> step.outcome() == UniversalValidationProfile.Outcome.NOT_RUN).count(),
                "evidence_count", evidence.size()));
        report.put("assurance_class", "SELF_VALIDATION_NONFINAL");
        report.put("independent_otester", "NOT_RUN");
        report.put("independent_oaudit", "NOT_RUN");
        report.put("final_claim_allowed", false);
        Path reportFile = runRoot.resolve("validation-report.json");
        Path evidenceFile = runRoot.resolve("evidence.json");
        write(reportFile, report);
        write(evidenceFile, evidence);
        write(runRoot.resolve("remediation-plans.json"), remediation);
        writeExternalAssuranceImportBinding(
                runRoot, runId, targetId, before.digest(), detected, run, receiptBody);
        TargetProvenanceRunVerifier.Verification provenanceVerification =
                new TargetProvenanceRunVerifier().verify(runRoot);
        if (!provenanceVerification.valid()) {
            throw new IllegalStateException("TARGET_PROVENANCE_RUN_EVIDENCE_INVALID:"
                    + String.join(",", provenanceVerification.reasons()));
        }
        Map<String, Object> scorePersistence = new PostgresqlValidationScoreStore(environment).persist(
                projectId, targetId, runId, run.sourceDigest(), run.receiptSha256(),
                run.completedAt(), scorecard, new PostgresqlValidationScoreStore.Evidence(
                        receiptBody, mapper.valueToTree(report), mapper.valueToTree(findings),
                        runtimeTargetProvenance.get("repository_commit_sha") == null ? null
                                : runtimeTargetProvenance.get("repository_commit_sha").toString(),
                        Hashing.file(evidenceFile), Hashing.file(reportFile)));
        return Map.ofEntries(
                Map.entry("contract", CONTRACT), Map.entry("profile", "UNIVERSAL"),
                Map.entry("run_id", runId), Map.entry("run_root", runRoot.toString()),
                Map.entry("receipt_file", run.receiptFile().toString()),
                Map.entry("receipt_sha256", run.receiptSha256()), Map.entry("decision", decision),
                Map.entry("target_provenance_sha256", runtimeTargetProvenance.get("provenance_sha256")),
                Map.entry("target_classification", runtimeTargetProvenance.get("target_classification")),
                Map.entry("real_target_universality_evidence_eligible", realTargetEvidenceEligible),
                Map.entry("provenance_evidence_integrity", "VERIFIED"),
                Map.entry("scorecard", mapper.convertValue(scorecard, Map.class)),
                Map.entry("score_persistence", scorePersistence),
                Map.entry("finding_count", findings.size()), Map.entry("evidence_count", evidence.size()),
                Map.entry("improvement_candidate_count", remediation.size()),
                Map.entry("source_mutation_detected", false), Map.entry("final_claim_allowed", false));
    }

    private void writeExternalAssuranceImportBinding(
            Path runRoot, String runId, String targetId, String sourceDigest,
            UniversalValidationProfile.Profile profile, UniversalValidationRunner.RunResult run,
            JsonNode receipt) throws Exception {
        String repositoryCommit = receipt.path("target_provenance").path("repository_commit_sha").asText("");
        if (!repositoryCommit.matches("[0-9a-f]{40}")) {
            // No surrogate commit is minted. A source-only target cannot satisfy the external
            // receipt contract's immutable Git subject binding and therefore remains NOT_CONFIGURED.
            return;
        }
        String assuranceRunId = "assurance-" + Hashing.sha256(runId).substring(0, 32);
        String permitId = "permit-" + Hashing.sha256(
                targetId + ":" + runId + ":" + sourceDigest + ":" + run.receiptSha256())
                .substring(0, 32);

        List<Map<String, Object>> policySteps = profile.steps().stream().map(step -> Map.<String, Object>ofEntries(
                Map.entry("step_id", step.stepId()),
                Map.entry("phase", step.phase().name()),
                Map.entry("kind", step.kind().name()),
                Map.entry("required", step.required()),
                Map.entry("executable", step.executable()),
                Map.entry("command_sha256", Hashing.sha256(mapper.valueToTree(step.command()).toString())),
                Map.entry("dependency_ids", step.dependsOn()),
                Map.entry("final_claim_allowed", false))).toList();
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("contract", "ONSURE_EXTERNAL_ASSURANCE_IMPORT_POLICY_V1");
        policy.put("scope", "EXTERNAL_RECEIPT_IMPORT_ONLY");
        policy.put("profile_id", profile.profileId());
        policy.put("target_id", targetId);
        policy.put("run_id", runId);
        policy.put("source_tree_sha256", sourceDigest);
        policy.put("subject_commit_sha", repositoryCommit);
        policy.put("subject_commit_binding_basis", "GIT_COMMIT");
        policy.put("technologies", profile.technologies().stream().sorted().toList());
        policy.put("environment_requirements", profile.environmentRequirements());
        policy.put("steps", policySteps);
        policy.put("independent_execution_performed", false);
        policy.put("final_claim_allowed", false);
        Path policyFile = runRoot.resolve("external-assurance-policy.json");
        write(policyFile, policy);

        Map<String, Object> permit = new LinkedHashMap<>();
        permit.put("contract", "ONSURE_EXTERNAL_ASSURANCE_IMPORT_PERMIT_V1");
        permit.put("permit_id", permitId);
        permit.put("assurance_run_id", assuranceRunId);
        permit.put("allowed_receipt_types", List.of("OTESTER", "OAUDIT"));
        permit.put("allowed_operation", "VERIFY_AND_IMPORT_ONLY");
        permit.put("target_id", targetId);
        permit.put("run_id", runId);
        permit.put("source_tree_sha256", sourceDigest);
        permit.put("subject_commit_sha", repositoryCommit);
        permit.put("universal_receipt_sha256", run.receiptSha256());
        permit.put("approval_granted", false);
        permit.put("independent_pass_claimed", false);
        permit.put("final_claim_allowed", false);
        Path permitFile = runRoot.resolve("external-assurance-permit.json");
        write(permitFile, permit);

        Map<String, UniversalValidationRunner.StepResult> results = new java.util.TreeMap<>();
        for (UniversalValidationRunner.StepResult result : run.steps()) results.put(result.stepId(), result);
        List<Map<String, Object>> executors = profile.steps().stream().map(step -> {
            UniversalValidationRunner.StepResult result = results.get(step.stepId());
            String identity = step.command().isEmpty()
                    ? "NOT_EXECUTABLE" : Path.of(step.command().get(0)).getFileName().toString();
            return Map.<String, Object>ofEntries(
                    Map.entry("step_id", step.stepId()),
                    Map.entry("executor_identity", identity),
                    Map.entry("command_sha256", Hashing.sha256(mapper.valueToTree(step.command()).toString())),
                    Map.entry("environment_sha256", result == null ? "NOT_RUN" : result.environmentSha256()),
                    Map.entry("output_sha256", result == null ? "NOT_RUN" : result.outputSha256()),
                    Map.entry("final_claim_allowed", false));
        }).toList();
        Map<String, Object> toolchain = new LinkedHashMap<>();
        toolchain.put("contract", "ONSURE_EXTERNAL_ASSURANCE_TOOLCHAIN_EVIDENCE_V1");
        toolchain.put("assurance_run_id", assuranceRunId);
        toolchain.put("environment_evidence", mapper.convertValue(
                receipt.path("environment_evidence"), Map.class));
        toolchain.put("executors", executors);
        toolchain.put("evidence_origin", "ONSURE_SELF_VALIDATION_NONFINAL");
        toolchain.put("independent_verification", "NOT_RUN");
        toolchain.put("final_claim_allowed", false);
        Path toolchainFile = runRoot.resolve("external-assurance-toolchain.json");
        write(toolchainFile, toolchain);

        Map<String, Object> binding = new LinkedHashMap<>();
        binding.put("contract", "ONSURE_EXTERNAL_ASSURANCE_BINDING_V1");
        binding.put("target_id", targetId);
        binding.put("run_id", runId);
        binding.put("assurance_run_id", assuranceRunId);
        binding.put("policy_file", policyFile.getFileName().toString());
        binding.put("permit_file", permitFile.getFileName().toString());
        binding.put("toolchain_evidence_file", toolchainFile.getFileName().toString());
        binding.put("binding_purpose", "EXTERNAL_RECEIPT_IMPORT_ONLY");
        binding.put("independent_receipts_imported", false);
        binding.put("final_claim_allowed", false);
        write(runRoot.resolve("external-assurance-binding.json"), binding);
    }

    private List<Map<String, Object>> universalFindings(UniversalValidationRunner.RunResult run) {
        List<Map<String, Object>> values = new ArrayList<>();
        for (UniversalValidationRunner.StepResult step : run.steps()) {
            if (!Set.of(
                    UniversalValidationProfile.Outcome.FAIL,
                    UniversalValidationProfile.Outcome.BLOCKED,
                    UniversalValidationProfile.Outcome.INCONCLUSIVE).contains(step.outcome())) continue;
            values.add(finding(
                    "UNIVERSAL_STEP_" + step.stepId().replaceAll("[^A-Za-z0-9]", "_").toUpperCase(
                            java.util.Locale.ROOT),
                    step.outcome() == UniversalValidationProfile.Outcome.FAIL ? "HIGH" : "MEDIUM",
                    step.stepId() + " 단계가 " + step.outcome() + " 상태입니다.",
                    "digest-bound step log와 reason " + step.reason() + "을 검토한 뒤 동일 snapshot에서 재실행하십시오."));
        }
        return List.copyOf(values);
    }

    private ProductCatalog catalog() {
        return new ProductCatalog(workspaceRoot.resolve(".onsure/product-catalog"));
    }

    private ProductCatalog.RegisteredTarget registered(String projectId, String targetId) throws Exception {
        return catalog().targets(projectId).stream()
                .filter(value -> targetId.equals(value.target().targetId()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("PROGRAM_TARGET_NOT_REGISTERED"));
    }

    private Map<String, Object> currentTargetProvenance(
            String targetId, Path source, String registrationSourceSha256) throws Exception {
        TargetProvenanceService service = new TargetProvenanceService(workspaceRoot);
        try {
            return service.requireCurrent(targetId, source, registrationSourceSha256);
        } catch (IllegalArgumentException missing) {
            if (!"TARGET_PROVENANCE_NOT_FOUND".equals(missing.getMessage())) throw missing;
            Map<String, Object> captured = service.capture(source, registrationSourceSha256, "AUTO");
            service.persist(targetId, captured);
            return captured;
        }
    }

    private Map<String, Object> targetProvenanceForRun(
            String targetId, Path source, String registrationSourceSha256) throws Exception {
        TargetProvenanceService service = new TargetProvenanceService(workspaceRoot);
        try {
            return service.load(targetId);
        } catch (IllegalArgumentException missing) {
            if (!"TARGET_PROVENANCE_NOT_FOUND".equals(missing.getMessage())) throw missing;
            Map<String, Object> captured = service.capture(source, registrationSourceSha256, "AUTO");
            service.persist(targetId, captured);
            return captured;
        }
    }

    private Map<String, Object> runCommand(Path sandbox, String id, List<String> command, Duration timeout)
            throws Exception {
        Instant started = Instant.now();
        Map<String, String> environment = new LinkedHashMap<>();
        for (String key : List.of("PATH", "JAVA_HOME", "LANG", "LC_ALL")) {
            String value = System.getenv(key);
            if (value != null) environment.put(key, value);
        }
        environment.put("GIT_TERMINAL_PROMPT", "0");
        BoundedProcessRunner.Result result = BoundedProcessRunner.run(
                command, sandbox, timeout, 4 * 1024 * 1024, environment, "READ_ONLY_VALIDATION_" + id);
        long duration = Duration.between(started, Instant.now()).toMillis();
        return Map.of(
                "command_id", id, "exit_code", result.exitCode(), "duration_millis", duration,
                "output_sha256", Hashing.sha256(result.output()), "output_bytes", result.output().getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
                "output_truncated", result.outputTruncated(), "output_content_recorded", false);
    }

    private SourceAnalysis analyze(Path source) throws Exception {
        long pom = 0, modules = 0, main = 0, tests = 0, publicTypes = 0;
        List<Path> files = sourceFiles(source);
        for (Path file : files) {
            String relative = Hashing.relative(source, file);
            if (relative.endsWith("pom.xml")) pom++;
            if (relative.startsWith("modules/") && relative.endsWith("/pom.xml")) modules++;
            if (relative.endsWith(".java")) {
                if (relative.contains("/src/test/") || relative.startsWith("src/test/")) tests++; else main++;
                String text = Files.readString(file);
                if (text.matches("(?s).*\\bpublic\\s+(?:class|interface|record|enum)\\s+.*")) publicTypes++;
            }
        }
        long dirty = gitDirtyCount(source);
        boolean license = List.of("LICENSE", "LICENSE.md", "LICENSE.txt", "COPYING", "NOTICE").stream()
                .anyMatch(name -> Files.isRegularFile(source.resolve(name), LinkOption.NOFOLLOW_LINKS));
        return new SourceAnalysis(pom, modules, main, tests, publicTypes, dirty, license, files.size());
    }

    private List<Map<String, Object>> findings(
            Path source, SourceAnalysis analysis, List<Map<String, Object>> commands,
            boolean sourceReferenceMatches) {
        List<Map<String, Object>> values = new ArrayList<>();
        if (!sourceReferenceMatches) values.add(finding(
                "SOURCE_REFERENCE_DRIFT", "HIGH", "등록된 source digest와 현재 검증 입력이 다릅니다.",
                "현재 입력의 소유권과 변경 범위를 검토한 뒤 새 불변 source reference로 재등록하십시오."));
        if (analysis.gitDirtyCount() > 0) values.add(finding(
                "SOURCE_WORKTREE_DIRTY", "MEDIUM", "검증 입력 working tree에 미커밋 변경이 있습니다.",
                "검증 기준 SHA와 변경 소유권을 확정한 뒤 재검증하십시오."));
        if (!analysis.licensePresent()) values.add(finding(
                "ROOT_LICENSE_UNDECLARED", "HIGH", "루트 라이선스가 선언되지 않았습니다.",
                "제품 소유자가 배포 전 라이선스를 확정해야 합니다."));
        for (Map<String, Object> command : commands) {
            if (((Number) command.get("exit_code")).intValue() != 0) values.add(finding(
                    "COMMAND_FAILED_" + command.get("command_id"), "HIGH",
                    command.get("command_id") + " 명령이 실패했습니다.",
                    "digest-bound 실행 로그를 격리 환경에서 검토하고 원인을 수정하십시오."));
            if (Boolean.TRUE.equals(command.get("output_truncated"))) values.add(finding(
                    "COMMAND_OUTPUT_TRUNCATED_" + command.get("command_id"), "MEDIUM",
                    command.get("command_id") + " 출력이 상한을 초과했습니다.",
                    "민감정보 노출 없이 별도 bounded 로그 증적을 생성하십시오."));
        }
        return List.copyOf(values);
    }

    private Map<String, Object> finding(String code, String severity, String title, String improvement) {
        return Map.of(
                "finding_id", "finding-" + code.toLowerCase(java.util.Locale.ROOT),
                "code", code, "severity", severity, "title", title,
                "improvement", improvement, "status", "OPEN", "final_claim_allowed", false);
    }

    private List<Map<String, Object>> evidence(
            TreeObservation tree, SourceAnalysis analysis, List<Map<String, Object>> commands, String profile) {
        List<Map<String, Object>> values = new ArrayList<>();
        values.add(Map.of(
                "evidence_id", "source-tree", "type", "SOURCE_DIGEST", "sha256", tree.digest(),
                "file_count", tree.fileCount(), "byte_count", tree.byteCount(), "read_only", true));
        values.add(Map.of(
                "evidence_id", "structure", "type", "STRUCTURE_ANALYSIS",
                "sha256", Hashing.sha256(analysis.toString()), "profile", profile,
                "public_type_candidate_count", analysis.publicTypeCount()));
        for (Map<String, Object> command : commands) {
            values.add(Map.of(
                    "evidence_id", "command-" + command.get("command_id"), "type", "BOUNDED_COMMAND",
                    "sha256", command.get("output_sha256"), "exit_code", command.get("exit_code"),
                    "duration_millis", command.get("duration_millis"), "output_content_recorded", false));
        }
        return List.copyOf(values);
    }

    private List<Map<String, Object>> remediation(List<Map<String, Object>> findings) {
        return findings.stream().map(finding -> Map.<String, Object>of(
                "plan_id", "plan-" + finding.get("code").toString().toLowerCase(java.util.Locale.ROOT),
                "finding_id", finding.get("finding_id"), "state", "CANDIDATE_REQUIRES_APPROVAL",
                "recommendation", finding.get("improvement"), "automatic_apply", false,
                "final_claim_allowed", false)).toList();
    }

    private TreeObservation inclusiveTreeDigest(Path source) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long[] count = {0L}, bytes = {0L};
        for (Path file : sourceFiles(source)) {
            String relative = Hashing.relative(source, file);
            digest.update(relative.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            digest.update((byte) 0);
            try (InputStream input = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                for (int read; (read = input.read(buffer)) >= 0;) {
                    digest.update(buffer, 0, read);
                    bytes[0] += read;
                    if (bytes[0] > MAX_SOURCE_BYTES) throw new IllegalArgumentException("PROGRAM_SOURCE_BYTE_LIMIT");
                }
            }
            digest.update((byte) 0);
            count[0]++;
            if (count[0] > MAX_SOURCE_FILES) throw new IllegalArgumentException("PROGRAM_SOURCE_FILE_LIMIT");
        }
        return new TreeObservation(HexFormat.of().formatHex(digest.digest()), count[0], bytes[0]);
    }

    private List<Path> sourceFiles(Path source) throws Exception {
        List<Path> files = new ArrayList<>();
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (!dir.equals(source) && excluded(source.relativize(dir))) return FileVisitResult.SKIP_SUBTREE;
                if (Files.isSymbolicLink(dir)) throw new IllegalArgumentException("PROGRAM_SOURCE_SYMLINK_PROHIBITED");
                return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (Files.isSymbolicLink(file)) throw new IllegalArgumentException("PROGRAM_SOURCE_SYMLINK_PROHIBITED");
                if (attrs.isRegularFile() && !excluded(source.relativize(file))) files.add(file);
                return FileVisitResult.CONTINUE;
            }
        });
        files.sort(Comparator.comparing(path -> Hashing.relative(source, path)));
        return List.copyOf(files);
    }

    private void copySnapshot(Path source, Path target) throws Exception {
        if (!target.startsWith(workspaceRoot) || Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("PROGRAM_SANDBOX_INVALID");
        }
        Files.createDirectories(target);
        for (Path file : sourceFiles(source)) {
            Path relative = source.relativize(file);
            Path destination = target.resolve(relative).normalize();
            if (!destination.startsWith(target)) throw new IllegalArgumentException("PROGRAM_SNAPSHOT_PATH_ESCAPE");
            Files.createDirectories(destination.getParent());
            Files.copy(file, destination, StandardCopyOption.COPY_ATTRIBUTES);
        }
    }

    private void deleteSandbox(Path sandbox) throws Exception {
        if (!sandbox.startsWith(workspaceRoot.resolve(".onsure/validation-sandboxes").normalize())) {
            throw new IllegalStateException("PROGRAM_SANDBOX_DELETE_BOUNDARY");
        }
        if (!Files.exists(sandbox, LinkOption.NOFOLLOW_LINKS)) return;
        try (var paths = Files.walk(sandbox)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                if (Files.isSymbolicLink(path)) throw new IllegalStateException("PROGRAM_SANDBOX_SYMLINK_DELETE_PROHIBITED");
                Files.deleteIfExists(path);
            }
        }
    }

    private long gitDirtyCount(Path source) throws Exception {
        BoundedProcessRunner.Result result = BoundedProcessRunner.run(
                List.of("git", "-C", source.toString(), "status", "--porcelain", "--untracked-files=all", "--", "."),
                source, Duration.ofSeconds(30), 4 * 1024 * 1024,
                Map.of("PATH", System.getenv().getOrDefault("PATH", "/usr/bin:/bin"), "GIT_TERMINAL_PROMPT", "0"),
                "READ_ONLY_GIT_STATUS");
        if (result.exitCode() != 0 || result.outputTruncated()) return -1L;
        return result.output().lines().filter(line -> !line.isBlank()).count();
    }

    private void write(Path file, Object value) throws Exception {
        Files.createDirectories(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName() + "." + UUID.randomUUID() + ".tmp");
        mapper.writeValue(temporary.toFile(), value);
        try {
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static boolean excluded(Path relative) {
        for (Path segment : relative) {
            String name = segment.toString();
            if (EXCLUDED_SEGMENTS.contains(name)) {
                return true;
            }
        }
        return false;
    }

    private static Path sourceRoot(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("PROGRAM_SOURCE_ROOT_REQUIRED");
        Path source = Path.of(raw).toAbsolutePath().normalize();
        if (source.getParent() == null || !Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(source)) throw new IllegalArgumentException("PROGRAM_SOURCE_ROOT_INVALID");
        return source;
    }

    private Path optionalWorkspaceFile(JsonNode request, String field) {
        JsonNode value = request.path(field);
        if (value.isMissingNode() || value.isNull() || value.asText("").isBlank()) return null;
        Path file = Path.of(value.asText()).toAbsolutePath().normalize();
        if (!file.startsWith(workspaceRoot)
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || Files.isSymbolicLink(file)) {
            throw new IllegalArgumentException("PROGRAM_INPUT_FILE_INVALID:" + field);
        }
        return file;
    }

    private static String id(JsonNode request, String field) {
        String value = request.path(field).asText();
        if (!value.matches("[A-Za-z0-9._-]{1,128}")) throw new IllegalArgumentException("PROGRAM_ID_INVALID:" + field);
        return value;
    }

    private static String text(JsonNode request, String field, int maximum) {
        String value = request.path(field).asText();
        if (value.isBlank() || value.length() > maximum) throw new IllegalArgumentException("PROGRAM_TEXT_INVALID:" + field);
        return value;
    }

    private record TreeObservation(String digest, long fileCount, long byteCount) {}
    private record SourceAnalysis(long pomCount, long moduleCount, long javaMainCount, long javaTestCount,
                                  long publicTypeCount, long gitDirtyCount, boolean licensePresent, long totalFiles) {}
}
