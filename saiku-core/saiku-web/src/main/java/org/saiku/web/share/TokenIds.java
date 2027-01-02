/*
 *   Copyright 2027 Spicule Ltd
 *   Apache License, Version 2.0.
 */
package org.saiku.web.share;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.saiku.service.security.SecretFileStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The id under which the record of a share or embed token is stored: the SHA-256 of the token. The token
 * itself is not on disk, so a copy of the files opens nothing (saiku#2802).
 */
public final class TokenIds {

    private static final Logger log = LoggerFactory.getLogger(TokenIds.class);
    private static final Pattern ID = Pattern.compile("^[0-9a-f]{64}$");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TokenIds() {}

    /** True for an id. A token is shorter, so an id never works as a token. */
    public static boolean isId(String value) {
        return value != null && ID.matcher(value).matches();
    }

    /** The id of a token; an id is its own. */
    public static String of(String tokenOrId) {
        if (isId(tokenOrId)) {
            return tokenOrId;
        }
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(tokenOrId.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The record as it is stored: with the id in place of the token. */
    public static byte[] stored(Object record, String id) throws IOException {
        ObjectNode json = MAPPER.valueToTree(record);
        json.put("token", id);
        return MAPPER.writeValueAsBytes(json);
    }

    /** Renames the files of earlier versions, which had the token as their name and in them. */
    public static void convert(Path dir) {
        List<Path> files;
        try (Stream<Path> all = Files.list(dir)) {
            files = all.toList();
        } catch (IOException e) {
            log.warn("Could not list {}", dir, e);
            return;
        }
        for (Path file : files) {
            String name = file.getFileName().toString();
            String token = name.replaceFirst("\\.json(\\.tmp)?$", "");
            if (token.equals(name) || isId(token)) {
                continue;
            }
            try {
                Path target = dir.resolve(of(token) + ".json");
                if (name.endsWith(".json") && !Files.exists(target)) {
                    JsonNode record = MAPPER.readTree(file.toFile());
                    if (!record.isObject() || !token.equals(record.path("token").asText())) {
                        continue; // not one of ours
                    }
                    SecretFileStore.writeOwnerOnly(target, stored(record, of(token)));
                }
                Files.delete(file);
            } catch (IOException e) {
                // Without the name: it is the token.
                log.warn(
                        "Could not convert a token file in {} ({})",
                        dir,
                        e.getClass().getSimpleName());
            }
        }
    }
}
