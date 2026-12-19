package sh.libre.scim.core;

/**
 * What a user refresh sends. All three modes read the same users: the enabled
 * users, and the disabled users that have a mapping.
 */
public enum RefreshMode {
    /** A full sync: create unmapped users and send every mapped user. */
    FULL,
    /** A changed-users sync: create unmapped users, and send a mapped user only if its body hash changed. */
    CHANGED,
    /** A role refresh: create nothing, and send a mapped user only if its body hash changed. */
    ROLE;

    boolean creates() {
        return this != ROLE;
    }

    boolean skipsUnchanged() {
        return this != FULL;
    }
}
