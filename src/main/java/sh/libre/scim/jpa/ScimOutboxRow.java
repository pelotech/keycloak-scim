package sh.libre.scim.jpa;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.NamedQueries;
import jakarta.persistence.NamedQuery;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;

/**
 * One Keycloak change that waits to be sent to one SCIM component. The row
 * holds the intent, not the body: the sender reads the Keycloak state when
 * it sends. Producers only insert rows, in the transaction of the change.
 *
 * <p>See {@code docs/design/2026-12-31-transactional-outbox-design.md}.
 */
@Entity
@Table(name = "SCIM_OUTBOX")
@NamedQueries({
    @NamedQuery(name = "outboxReady", query = "from ScimOutboxRow r where r.componentId = :componentId"
        + " and r.state = 'ready' and r.nextAt <= :now"
        + " and (r.type <> 'Members' or r.createdAt <= :membersBefore) order by r.id"),
    @NamedQuery(name = "outboxDueComponents", query = "select distinct r.realmId, r.componentId from ScimOutboxRow r"
        + " where r.state = 'ready' and r.nextAt <= :now"),
    @NamedQuery(name = "outboxDueCount", query = "select count(r) from ScimOutboxRow r"
        + " where r.state = 'ready' and r.nextAt <= :now"),
    @NamedQuery(name = "outboxKeyRows", query = "from ScimOutboxRow r where r.componentId = :componentId"
        + " and r.type = :type and r.resourceId = :resourceId order by r.id"),
    @NamedQuery(name = "outboxDelete", query = "delete from ScimOutboxRow r where r.id in :ids"),
    @NamedQuery(name = "outboxFail", query = "update ScimOutboxRow r set r.attempts = r.attempts + 1,"
        + " r.lastError = :error, r.nextAt = :nextAt,"
        + " r.state = case when r.attempts + 1 >= :maxAttempts then 'failed' else 'ready' end"
        + " where r.id in :ids"),
    @NamedQuery(name = "outboxPause", query = "update ScimOutboxRow r set r.nextAt = :until"
        + " where r.componentId = :componentId and r.state = 'ready' and r.nextAt < :until"),
    @NamedQuery(name = "outboxCounts", query = "select r.state, count(r), min(r.createdAt) from ScimOutboxRow r"
        + " where r.componentId = :componentId group by r.state"),
    @NamedQuery(name = "outboxCountsAll", query = "select r.state, count(r), min(r.createdAt) from ScimOutboxRow r"
        + " group by r.state"),
    @NamedQuery(name = "outboxFailed", query = "from ScimOutboxRow r where r.componentId = :componentId"
        + " and r.state = 'failed' order by r.id"),
    @NamedQuery(name = "outboxRetry", query = "update ScimOutboxRow r set r.state = 'ready', r.attempts = 0,"
        + " r.nextAt = 0 where r.componentId = :componentId and r.state = 'failed'"),
    @NamedQuery(name = "outboxRetryKey", query = "update ScimOutboxRow r set r.state = 'ready', r.attempts = 0,"
        + " r.nextAt = 0 where r.componentId = :componentId and r.state = 'failed'"
        + " and r.type = :type and r.resourceId = :resourceId"),
})
public class ScimOutboxRow {

    public static final String USER = "User";
    public static final String GROUP = "Group";
    /** Membership changes of one group. {@code resourceId} is the group, {@code memberId} the user. */
    public static final String MEMBERS = "Members";
    /**
     * The groups of one user that an LDAP import changed. {@code resourceId}
     * is the user. The send compares the user's groups with the groups sent
     * before, and sends the difference. Its op is {@code replace}.
     */
    public static final String LDAP_GROUPS = "LdapGroups";

    /** User or Group: create when there is no mapping, else replace. */
    public static final String CREATE = "create";
    /** User or Group: replace. Create only when the component allows a create on update. */
    public static final String REPLACE = "replace";
    /** User: replace, and never create. */
    public static final String REPLACE_ONLY = "replace-only";
    /** User: replace only when the SCIM body changed since the last send. */
    public static final String IF_CHANGED = "if-changed";
    public static final String DELETE = "delete";
    public static final String ADD = "add";
    public static final String REMOVE = "remove";

    public static final String READY = "ready";
    public static final String FAILED = "failed";

    /** The longest {@code lastError} that the column holds. */
    public static final int ERROR_LENGTH = 1024;

    /** From a sequence with allocation size 1, so that the id order is the insert order. */
    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "scimOutboxSeq")
    @SequenceGenerator(name = "scimOutboxSeq", sequenceName = "SCIM_OUTBOX_SEQ", allocationSize = 1)
    @Column(name = "ID", nullable = false)
    private Long id;

    @Column(name = "REALM_ID", nullable = false)
    private String realmId;

    @Column(name = "COMPONENT_ID", nullable = false)
    private String componentId;

    @Column(name = "TYPE", nullable = false)
    private String type;

    @Column(name = "RESOURCE_ID", nullable = false)
    private String resourceId;

    @Column(name = "OP", nullable = false)
    private String op;

    @Column(name = "MEMBER_ID")
    private String memberId;

    @Column(name = "CREATED_AT", nullable = false)
    private long createdAt;

    @Column(name = "ATTEMPTS", nullable = false)
    private int attempts;

    @Column(name = "NEXT_AT", nullable = false)
    private long nextAt;

    @Column(name = "LAST_ERROR", length = ERROR_LENGTH)
    private String lastError;

    @Column(name = "STATE", nullable = false)
    private String state = READY;

    public ScimOutboxRow() {
    }

    public ScimOutboxRow(String realmId, String componentId, String type, String resourceId, String op,
            String memberId, long createdAt) {
        this.realmId = realmId;
        this.componentId = componentId;
        this.type = type;
        this.resourceId = resourceId;
        this.op = op;
        this.memberId = memberId;
        this.createdAt = createdAt;
    }

    public Long getId() { return id; }
    /** For tests: the database sets the id. */
    public void setId(Long id) { this.id = id; }
    public String getRealmId() { return realmId; }
    public String getComponentId() { return componentId; }
    public String getType() { return type; }
    public String getResourceId() { return resourceId; }
    public String getOp() { return op; }
    public String getMemberId() { return memberId; }
    public long getCreatedAt() { return createdAt; }
    public int getAttempts() { return attempts; }
    public long getNextAt() { return nextAt; }
    public String getLastError() { return lastError; }
    public String getState() { return state; }
    /** For tests: the store changes the state with an update query. */
    public void setState(String state) { this.state = state; }
}
