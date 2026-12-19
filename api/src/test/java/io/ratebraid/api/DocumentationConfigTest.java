package io.ratebraid.api;

import io.ratebraid.core.policy.PolicyCompiler;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Keep executable YAML in the user-facing guides compatible with the actual parser. */
class DocumentationConfigTest {

    @Test
    void documentedPoliciesCompile() throws Exception {
        Path root = Path.of("..");
        var yamlBlock = Pattern.compile("(?m)^```yaml\\R(.*?)^```$", Pattern.DOTALL);
        for (String document : List.of("README.md", "docs/GETTING_STARTED.md", "docs/POLICY_REFERENCE.md")) {
            var matcher = yamlBlock.matcher(Files.readString(root.resolve(document)));
            int count = 0;
            while (matcher.find()) {
                var yaml = matcher.group(1);
                var policies = PolicyCompiler.fromYaml(new ByteArrayInputStream(
                        yaml.getBytes(StandardCharsets.UTF_8)));
                assertTrue(!policies.policies().isEmpty(), document);
                count++;
            }
            assertTrue(count > 0, document);
        }
        PolicyCompiler.fromYaml(root.resolve("examples/config/limits.yaml"));
    }
}
