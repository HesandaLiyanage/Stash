package dev.stash.config;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.nio.file.Path;

/** The whole yaml file. Each top-level section is its own record. */
public record StashConfig(NodeConfig node, HttpConfig http) {

    public static StashConfig load(Path yamlFile) throws IOException {
        ObjectMapper yaml = new ObjectMapper(new YAMLFactory());
        // Every key is required: a missing key (or section) fails at startup with its name in the message.
        // Without this, a missing "port" would silently become 0 (the int default).
        yaml.enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES);
        yaml.enable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES);
        // Unknown keys (typos like "prot") also fail; that is Jackson's default.
        return yaml.readValue(yamlFile.toFile(), StashConfig.class);
    }
}
