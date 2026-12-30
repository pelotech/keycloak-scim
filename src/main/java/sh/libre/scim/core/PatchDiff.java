package sh.libre.scim.core;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.captaingoldfish.scim.sdk.common.constants.AttributeNames;
import de.captaingoldfish.scim.sdk.common.constants.enums.PatchOp;
import de.captaingoldfish.scim.sdk.common.request.PatchOpRequest;
import de.captaingoldfish.scim.sdk.common.request.PatchRequestOperation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/**
 * The PATCH of only the user attributes that changed since the last send.
 *
 * <p>The state of a send is a map from each attribute path to a short hash
 * of its value. It holds no values, so the mapping table holds no user data,
 * and each row stays small. A path in the old state but not in the new one
 * gets a {@code remove}.
 */
final class PatchDiff {

    /** The longest state that fits the column. A longer state is not stored, so each PATCH is full. */
    static final int MAX_STATE_LENGTH = 4000;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<TreeMap<String, String>> STATE = new TypeReference<>() {};

    private PatchDiff() {}

    /** Path to value hash, for each {@code replace} of a full PATCH. */
    static Map<String, String> stateOf(PatchOpRequest full) {
        var state = new TreeMap<String, String>();
        for (var op : full.getOperations()) {
            op.getPath().ifPresent(path -> state.put(path, hash(String.valueOf(op.get(AttributeNames.RFC7643.VALUE)))));
        }
        return state;
    }

    /** The state as stored, or null when it is too long for the column. */
    static String encode(Map<String, String> state) {
        try {
            String text = JSON.writeValueAsString(state);
            return text.length() > MAX_STATE_LENGTH ? null : text;
        } catch (Exception e) {
            return null;
        }
    }

    /** The stored state, or null when there is none or it does not parse. */
    static Map<String, String> decode(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return JSON.readValue(text, STATE);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The operations of {@code full} whose value changed since {@code old},
     * and a {@code remove} for each old path that {@code full} no longer has.
     * Empty when nothing changed.
     */
    static PatchOpRequest diff(PatchOpRequest full, Map<String, String> old) {
        var now = stateOf(full);
        var ops = new ArrayList<PatchRequestOperation>();
        for (var op : full.getOperations()) {
            String path = op.getPath().orElse(null);
            if (path == null || !now.get(path).equals(old.get(path))) {
                ops.add(op);
            }
        }
        for (String path : old.keySet()) {
            if (!now.containsKey(path)) {
                ops.add(ScimPatchOps.op(PatchOp.REMOVE, path, null));
            }
        }
        return new PatchOpRequest(ops);
    }

    private static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            // 64 bits: a collision only skips one attribute until its next change.
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
