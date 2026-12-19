package com.redhat.lightwell.attestation.model;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Full attestation: summary metadata plus the decoded in-toto statement.
 *
 * <p>The payload is the JSON-decoded content of the DSSE envelope's base64 {@code payload}
 * field, containing {@code _type}, {@code subject}, {@code predicateType}, and {@code predicate}.
 *
 * @param summary extracted metadata (predicate type, signer, date, verification state)
 * @param payload the full decoded in-toto statement as a JSON tree
 */
public record AttestationDetail(
        AttestationSummary summary,
        JsonNode payload) {
}
