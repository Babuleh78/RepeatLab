package io.repeatlab.ingestion;

import static io.repeatlab.ingestion.OrdersDataset.equalText;
import static io.repeatlab.ingestion.StrictJson.require;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Reader and binary-class scorer for the numeric B3 export. No Python runtime is needed here. */
final class BoostingModel {
    static final String FILE = "model.json";
    private static final int ITERATIONS = 100;
    private static final int MAX_LEAVES = 15;
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private final JsonNode data;
    private final double baseline;
    private final List<Node[]> trees;

    private BoostingModel(JsonNode data, double baseline, List<Node[]> trees) {
        this.data = data;
        this.baseline = baseline;
        this.trees = trees;
    }

    static Map<String, Object> parameters() {
        var config = Json.object("categorical_features", null, "class_weight", null, "early_stopping", false,
                "l2_regularization", 0.0, "learning_rate", 0.1, "loss", "log_loss", "max_bins", 255,
                "max_iter", ITERATIONS, "max_leaf_nodes", MAX_LEAVES, "min_samples_leaf", 20, "random_state", 42);
        return Json.object("model", "B3", "features", ActivityAnalytics.FEATURES, "dtype", "float64",
                "missing_values", "native_nan", "all_missing", "drop_training_column",
                "openmp_threads", 1, "hist_gradient_boosting", config);
    }

    static BoostingModel read(Path file) throws IOException {
        require(Files.size(file) <= MAX_BYTES, "Model exceeds the supported size");
        return parse(StrictJson.read(file));
    }

    static BoostingModel load(Path source, Path staging, String version) throws IOException {
        Path file = staging.resolve(FILE);
        try (var stream = ArtifactFiles.open(source.resolve(FILE))) {
            byte[] content = stream.readNBytes(MAX_BYTES + 1);
            require(content.length <= MAX_BYTES, "Model exceeds the supported size");
            Files.write(file, content, java.nio.file.StandardOpenOption.CREATE_NEW);
        }
        require(Json.hash(file).equals(version), "Model version does not match the requested SHA-256");
        var model = read(file);
        JsonNode manifest = StrictJson.read(source.resolve("manifest.json"));
        require(StrictJson.parse(Json.encode(model.manifest(version))).equals(manifest), "Inconsistent model manifest");
        return model;
    }

    static BoostingModel parse(JsonNode model) throws IOException {
        StrictJson.keys(model, "schema", "schema_version", "model", "sklearn_version", "generator_commit",
                "training_cutoff", "freeze_time", "horizon_days", "feature_version", "feature_allowlist",
                "config_sha256", "sql_sha256", "input_manifest_sha256", "experiments_manifest_sha256",
                "training_snapshots", "training_rows", "training_positives", "parameters", "observed_features",
                "baseline", "trees", "data_status");
        StrictJson.version(model);
        equalText(model, "schema", "repeatlab-purchase-b3");
        equalText(model, "model", "B3");
        equalText(model, "sklearn_version", "1.9.1");
        equalText(model, "feature_version", "activity-v1");
        require(StrictJson.text(model.get("generator_commit")).matches("[0-9a-f]{40}"), "Invalid generator revision");
        require(Set.of("ok", "quarantined").contains(StrictJson.text(model.get("data_status"))), "Invalid model quality");
        require(!time(model, "freeze_time").isBefore(time(model, "training_cutoff")), "Invalid model chronology");
        StrictJson.integer(model.get("horizon_days"), 30, 30);
        StrictJson.integer(model.get("training_snapshots"), 1, Integer.MAX_VALUE);
        long rows = StrictJson.integer(model.get("training_rows"), 2, Long.MAX_VALUE);
        StrictJson.integer(model.get("training_positives"), 1, rows - 1);
        for (String key : List.of("config_sha256", "input_manifest_sha256", "experiments_manifest_sha256"))
            StrictJson.hash(model.get(key));
        StrictJson.keys(model.get("sql_sha256"), "activity_features.sql");
        StrictJson.hash(model.get("sql_sha256").get("activity_features.sql"));
        require(StrictJson.parse(Json.encode(parameters())).equals(model.get("parameters")),
                "Unsupported model parameters");
        var features = ActivityAnalytics.FEATURES;
        require(StrictJson.parse(Json.encode(features)).equals(model.get("feature_allowlist")), "Unknown model features");
        JsonNode observed = model.get("observed_features");
        // A complete window supplies both count and amount. Short training histories can omit trailing pairs.
        require(observed.isArray() && observed.size() % 2 == 1 && observed.size() <= features.size(),
                "Invalid observed features");
        for (int i = 0; i < observed.size(); i++)
            require(features.get(i).equals(StrictJson.text(observed.get(i))), "Invalid observed feature order");
        var trees = new ArrayList<Node[]>();
        JsonNode encoded = model.get("trees");
        require(encoded.isArray() && encoded.size() == ITERATIONS, "Invalid tree count");
        for (var tree : encoded) trees.add(tree(tree, observed.size()));
        return new BoostingModel(model, finite(model.get("baseline")), trees);
    }

    private static LocalDateTime time(JsonNode model, String field) throws IOException {
        var time = ObservedOrdersArguments.parseBound(StrictJson.text(model.get(field)));
        equalText(model, field, DevelopmentCalendar.format(time));
        return time;
    }

    private static double finite(JsonNode node) throws IOException {
        require(node.isNumber() && Double.isFinite(node.doubleValue()), "Expected a finite model value");
        return node.doubleValue();
    }

    private record Node(int feature, double value, boolean missingLeft, int left, int right) {}

    private static Node[] tree(JsonNode tree, int features) throws IOException {
        require(tree.isArray() && tree.size() % 2 == 1 && tree.size() < 2 * MAX_LEAVES, "Invalid tree size");
        Node[] nodes = new Node[tree.size()];
        boolean[] reached = new boolean[nodes.length];
        reached[0] = true;
        for (int i = 0; i < nodes.length; i++) {
            require(reached[i], "Unreachable tree node");
            JsonNode n = tree.get(i);
            if (n.has("value")) {
                StrictJson.keys(n, "value");
                nodes[i] = new Node(-1, finite(n.get("value")), false, -1, -1);
            } else {
                StrictJson.keys(n, "feature", "threshold", "missing_left", "left", "right");
                int feature = (int) StrictJson.integer(n.get("feature"), 0, features - 1);
                require(n.get("missing_left").isBoolean(), "Invalid missing value direction");
                // Children always follow their only parent. This also excludes cycles and shared subtrees.
                int left = (int) StrictJson.integer(n.get("left"), i + 1, nodes.length - 1);
                int right = (int) StrictJson.integer(n.get("right"), i + 1, nodes.length - 1);
                require(left != right && !reached[left] && !reached[right], "Duplicate tree child");
                reached[left] = reached[right] = true;
                nodes[i] = new Node(feature, finite(n.get("threshold")), n.get("missing_left").booleanValue(), left, right);
            }
        }
        return nodes;
    }

    double probability(double[] values) throws IOException {
        double margin = baseline;
        for (Node[] tree : trees) {
            Node n = tree[0];
            while (n.feature >= 0) {
                double x = values[n.feature];
                boolean left = Double.isNaN(x) ? n.missingLeft : x <= n.value;
                n = tree[left ? n.left : n.right];
            }
            margin += n.value; // Exported leaves already include the learning rate.
        }
        require(Double.isFinite(margin), "Nonfinite prediction margin");
        double exp = Math.exp(-Math.abs(margin));
        return (margin >= 0 ? 1.0 : exp) / (1.0 + exp);
    }

    JsonNode metadata() { return data; }
    LocalDateTime freezeTime() throws IOException { return time(data, "freeze_time"); }
    String configHash() { return data.get("config_sha256").textValue(); }
    String sqlHash() { return data.get("sql_sha256").get("activity_features.sql").textValue(); }
    String status() { return data.get("data_status").textValue(); }

    Map<String, Object> manifest(String version) {
        var result = Json.object("schema", "repeatlab-purchase-model", "schema_version", 1, "status", "completed",
                "policy_version", "purchase-train-v1", "model_version", version, "artifacts", Map.of(FILE, version));
        for (String field : List.of("model", "sklearn_version", "generator_commit", "training_cutoff", "freeze_time",
                "horizon_days", "feature_version", "feature_allowlist", "config_sha256", "sql_sha256", "data_status",
                "input_manifest_sha256", "experiments_manifest_sha256", "training_snapshots", "training_rows",
                "training_positives")) result.put(field, data.get(field));
        return result;
    }
}
