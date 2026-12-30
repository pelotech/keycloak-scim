package sh.libre.scim.core;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import jakarta.persistence.NoResultException;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import de.captaingoldfish.scim.sdk.common.request.PatchOpRequest;
import de.captaingoldfish.scim.sdk.common.request.PatchRequestOperation;
import de.captaingoldfish.scim.sdk.common.constants.enums.PatchOp;
import de.captaingoldfish.scim.sdk.common.resources.Group;
import de.captaingoldfish.scim.sdk.common.resources.multicomplex.Member;
import de.captaingoldfish.scim.sdk.common.resources.complex.Meta;
import org.jboss.logging.Logger;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.utils.KeycloakModelUtils;
import sh.libre.scim.config.ScimSettings;
import sh.libre.scim.jpa.ScimResource;
import sh.libre.scim.storage.ScimStorageProviderFactory;

public class GroupAdapter extends Adapter<GroupModel, Group> {

    private static final String GROUP_FILTER_PATTERN_NOTE = GroupAdapter.class.getName() + ".group-filter-pattern";

    /** The provider ID of Keycloak's LDAP group mapper. */
    static final String LDAP_GROUP_MAPPER = "group-ldap-mapper";

    // The user mappings of this component that belong to the group. A plain
    // query, so it loads no UserModel and cannot start an LDAP import.
    private static final String MEMBER_EXTERNAL_IDS = """
        select distinct r.externalId from UserGroupMembershipEntity m, ScimResource r
         where m.groupId = :groupId
           and r.id = m.user.id and r.realmId = :realmId
           and r.componentId = :componentId and r.type = 'User'
         order by r.externalId""";

    private String displayName;
    /** Local user IDs read from a remote group by an import. */
    private Set<String> members = new HashSet<String>();
    /** The remote IDs of the members, sorted, read from a local group. */
    private List<String> memberExternalIds = List.of();
    /** Whether {@link #toPatch()} also replaces the member list. A sync and an adopt after a 409 set it. */
    boolean patchMembers;

    public GroupAdapter(KeycloakSession session, String componentId) {
        super(session, componentId, "Group", Logger.getLogger(GroupAdapter.class));
    }

    /**
     * An adapter for a sync. Its PATCH also replaces the member list, so one
     * request repairs lost adds and lost removes.
     */
    static GroupAdapter forSync(KeycloakSession session, String componentId) {
        var adapter = new GroupAdapter(session, componentId);
        adapter.patchMembers = true;
        return adapter;
    }

    /**
     * Whether Keycloak reads this group's members from LDAP instead of the
     * database. An LDAP group mapper in any mode other than IMPORT does that
     * for each group under its groups path. The database then holds only
     * some of the members, or none.
     */
    static boolean membersInLdap(RealmModel realm, GroupModel group) {
        String path = null;
        for (var mapper : (Iterable<ComponentModel>) realm.getComponentsStream()
                .filter(c -> LDAP_GROUP_MAPPER.equals(c.getProviderId()))::iterator) {
            if ("IMPORT".equals(mapper.get("mode"))) {
                continue;
            }
            String groupsPath = mapper.get("groups.path");
            if (groupsPath == null || groupsPath.isBlank() || "/".equals(groupsPath)) {
                return true;
            }
            if (path == null) {
                path = KeycloakModelUtils.buildGroupPath(group);
            }
            if (path.equals(groupsPath) || path.startsWith(groupsPath + "/")) {
                return true;
            }
        }
        return false;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        if (this.displayName == null) {
            this.displayName = displayName;
        }
    }

    @Override
    public Class<Group> getResourceClass() {
        return Group.class;
    }

    /**
     * Returns {@code true} when the group is not a descendant of the group
     * identified by the {@code groups-under} configuration setting, meaning the
     * group should be excluded from SCIM propagation.
     *
     * <p>The check walks the ancestor chain upward from the group's immediate
     * parent via repeated calls to {@link GroupModel#getParent()} until a
     * matching ancestor is found or the root is reached. The named container
     * group itself is <em>not</em> propagated — only its children,
     * grandchildren, and deeper descendants are.
     * Values starting with {@code /} match the ancestor's exact full Keycloak
     * path; other values match its exact name. Surrounding whitespace is trimmed.
     *
     * <p>When no setting is configured (absent, {@code null}, or blank), this
     * method always returns {@code false} and all groups are propagated.
     *
     * <p><strong>Interaction with {@code groups-name-regex}:</strong> when both
     * {@code groups-under} and {@code groups-name-regex} are set, a group must
     * satisfy <em>both</em> conditions to be propagated. Each check contributes
     * independently to the {@code skip} flag via a logical OR.
     *
     * <p><strong>Membership note:</strong> when a group is excluded by this
     * filter, its membership changes are also suppressed on all paths.
     * Memberships skipped while the filter is active are <em>not</em>
     * backfilled automatically; a {@code sync-export} must be triggered
     * manually to reconcile missing memberships after the filter is changed.
     *
     * @param group the Keycloak group model being evaluated
     * @return {@code true} if the group should be skipped, {@code false} if it
     *         should be propagated
     */
    boolean skippedBySubgroupOf(GroupModel group) {
        var model = getModel();
        String container = model == null ? null : ScimSettings.of(model).groupsUnder();
        if (container == null || container.isBlank()) {
            return false;
        }
        container = container.trim();
        boolean matchPath = container.startsWith("/");
        // Walk from the immediate parent up to the root. The group itself is
        // never the container — descendants only.
        for (var ancestor = group.getParent(); ancestor != null; ancestor = ancestor.getParent()) {
            if (container.equals(matchPath ? KeycloakModelUtils.buildGroupPath(ancestor) : ancestor.getName())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns {@code true} when this group's display name does not match the
     * configured {@code groups-name-regex} regular expression, meaning the group
     * should be excluded from SCIM propagation.
     *
     * <p>The pattern uses <em>full-match</em> semantics ({@link java.util.regex.Matcher#matches()}),
     * so the expression must cover the entire display name, not just a substring.
     * For example, the pattern {@code engineering} matches only a group named
     * exactly {@code engineering}; use {@code engineering.*} to match all groups
     * whose name starts with that prefix.
     * The compiled pattern is cached in a transient component-model note and
     * reused while the trimmed configuration value remains unchanged.
     *
     * <p>When no pattern is configured (setting absent, {@code null}, or blank),
     * this method always returns {@code false} and all groups are propagated.
     *
     * <p><strong>Membership note:</strong> when a group is excluded by this
     * filter, its membership changes (user join / leave events) are also
     * suppressed on all paths — admin-REST events, LDAP federation import, and
     * sync. Memberships skipped while the filter is active are <em>not</em>
     * backfilled automatically when the filter is later removed or changed; a
     * {@code sync-export} must be triggered manually to reconcile missing
     * memberships.
     *
     * @param group the Keycloak group model being evaluated
     * @return {@code true} if the group should be skipped, {@code false} if it
     *         should be propagated
     */
    boolean skippedByGroupFilter(GroupModel group) {
        var model = getModel();
        String pattern = model == null ? null : ScimSettings.of(model).groupsNameRegex();
        if (pattern == null || pattern.isBlank()) {
            return false;
        }
        String expression = pattern.trim();
        Pattern compiled = model.getNote(GROUP_FILTER_PATTERN_NOTE);
        if (compiled == null || !compiled.pattern().equals(expression)) {
            compiled = Pattern.compile(expression);
            model.setNote(GROUP_FILTER_PATTERN_NOTE, compiled);
        }
        return !compiled.matcher(group.getName()).matches();
    }

    @Override
    public void apply(GroupModel group) {
        setId(group.getId());
        setDisplayName(group.getName());
        this.skip = "true".equals(group.getFirstAttribute("scim-skip"))
                || skippedByGroupFilter(group)
                || skippedBySubgroupOf(group);
        if (this.skip) {
            return;
        }
        if (membersInLdap(realm, group)) {
            // Only Keycloak's user search sees the LDAP members. It can import
            // users, so a sync skips these groups and never comes here.
            this.memberExternalIds = session.users().getGroupMembersStream(realm, group)
                .map(user -> query("findById", user.getId(), "User").getResultStream().findFirst())
                .flatMap(Optional::stream)
                .map(ScimResource::getExternalId)
                .distinct()
                .sorted()
                .toList();
            return;
        }
        this.memberExternalIds = em.createQuery(MEMBER_EXTERNAL_IDS, String.class)
            .setParameter("groupId", group.getId())
            .setParameter("realmId", realmId)
            .setParameter("componentId", componentId)
            .getResultList();
    }

    /**
     * Like {@link #apply(GroupModel)} but WITHOUT enumerating the group's
     * members. Used to provision a group for membership propagation, where the
     * member list is neither needed (members are added via the single-member
     * delta PATCH) nor safe to read: on a federated group,
     * {@code getGroupMembersStream} re-imports every member, re-firing
     * {@code onImportUserFromLDAP} and causing an unbounded re-import loop.
     * Sets id, displayName, and the {@code scim-skip} flag only.
     */
    public void applyForProvisioning(GroupModel group) {
        setId(group.getId());
        setDisplayName(group.getName());
        this.skip = "true".equals(group.getFirstAttribute("scim-skip"))
                || skippedByGroupFilter(group)
                || skippedBySubgroupOf(group);
    }

    @Override
    public void apply(Group group) {
        setExternalId(group.getId().get());
        setDisplayName(group.getDisplayName().get());
        var groupMembers = group.getMembers();
        if (groupMembers != null && groupMembers.size() > 0) {
            this.members = new HashSet<String>();
            for (var groupMember : groupMembers) {
                var userMapping = this.query("findByExternalId", groupMember.getValue().get(), "User")
                        .getSingleResult();
                this.members.add(userMapping.getId());
            }
        }
    }

    @Override
    public Group toSCIM(Boolean addMeta) {
        var group = new Group();
        group.setId(externalId);
        group.setExternalId(id);
        group.setDisplayName(displayName);
        if (!memberExternalIds.isEmpty()) {
            group.setMembers(memberExternalIds.stream()
                .map(value -> Member.builder().value(value).ref("Users/" + value).build())
                .toList());
        }
        if (addMeta) {
            var meta = new Meta();
            try {
                var uri = new URI("Groups/" + externalId);
                meta.setLocation(uri.toString());
            } catch (URISyntaxException e) {
            }
            group.setMeta(meta);
        }
        return group;
    }

    /**
     * The body of a create with at most {@code batchSize} members. With
     * {@code groups-update-method=patch}, {@link #remainingMemberPatches}
     * adds the other members after the create.
     */
    Group toCreate(int batchSize) {
        var group = toSCIM(false);
        if (memberExternalIds.size() > batchSize) {
            group.setMembers(memberExternalIds.subList(0, batchSize).stream()
                .map(value -> Member.builder().value(value).ref("Users/" + value).build())
                .toList());
        }
        return group;
    }

    /** The PATCH adds for the members that {@link #toCreate} left out, with at most {@code batchSize} in each. */
    List<PatchOpRequest> remainingMemberPatches(int batchSize) {
        var patches = new ArrayList<PatchOpRequest>();
        for (int from = batchSize; from < memberExternalIds.size(); from += batchSize) {
            patches.add(membershipPatch(
                memberExternalIds.subList(from, Math.min(memberExternalIds.size(), from + batchSize)), List.of()));
        }
        return patches;
    }

    @Override
    public Boolean entityExists() {
        if (this.id == null) {
            return false;
        }
        var group = session.groups().getGroupById(realm, id);
        if (group != null) {
            return true;
        }
        return false;
    }

    @Override
    public Boolean tryToMap() {
        var group = session.groups().getGroupsStream(realm).filter(x -> x.getName() == displayName).findFirst();
        if (group.isPresent()) {
            setId(group.get().getId());
            return true;
        }
        return false;
    }

    @Override
    public void createEntity() {
        var group = session.groups().createGroup(realm, displayName);
        this.id = group.getId();
        for (String mId : members) {
            try {
                var user = session.users().getUserById(realm, mId);
                if (user == null) {
                    throw new NoResultException();
                }
                user.joinGroup(group);
            } catch (Exception e) {
                LOGGER.warn(e);
            }
        }
    }

    @Override
    public Stream<GroupModel> getResourceStream() {
        return this.session.groups().getGroupsStream(this.session.getContext().getRealm());
    }

    @Override
    public PatchOpRequest toPatch() {
        // An event update (a rename) sends only the group's own attributes.
        // Single-member PATCHes send the membership changes. A sync also
        // replaces the member list: RFC 7644 section 3.5.2.3 says a replace
        // with no filter replaces all values. So one request repairs a lost
        // add or a lost remove.
        return patchWithMembers(memberExternalIds);
    }

    /**
     * The PATCH requests of a replace, with at most {@code batchSize} members
     * in each. The first request replaces the name, the externalId and the
     * member list with the first members. Each next request adds more
     * members. Until the last request is sent, the server has only part of
     * the members. A failed request stops the sync of the group, and the next
     * sync sends the group again.
     */
    List<PatchOpRequest> toPatches(int batchSize) {
        if (!patchMembers || memberExternalIds.size() <= batchSize) {
            return List.of(toPatch());
        }
        var patches = new ArrayList<PatchOpRequest>();
        patches.add(patchWithMembers(memberExternalIds.subList(0, batchSize)));
        for (int from = batchSize; from < memberExternalIds.size(); from += batchSize) {
            patches.add(membershipPatch(
                memberExternalIds.subList(from, Math.min(memberExternalIds.size(), from + batchSize)), List.of()));
        }
        return patches;
    }

    private PatchOpRequest patchWithMembers(List<String> externalIds) {
        var nodes = JsonNodeFactory.instance;
        var ops = new ArrayList<PatchRequestOperation>(List.of(
            ScimPatchOps.replace("displayName", nodes.textNode(displayName)),
            ScimPatchOps.replace("externalId", nodes.textNode(id))));
        if (patchMembers) {
            if (externalIds.isEmpty()) {
                // A replace with an empty list is not clear in RFC 7644. A remove is.
                ops.add(ScimPatchOps.op(PatchOp.REMOVE, "members", null));
            } else {
                var list = nodes.arrayNode();
                externalIds.forEach(value -> list.add(Member.builder().value(value).build()));
                ops.add(ScimPatchOps.op(PatchOp.REPLACE, "members", list));
            }
        }
        return new PatchOpRequest(ops);
    }

    /**
     * Builds a minimal single-member PATCH for a {@code GROUP_MEMBERSHIP}
     * change — one ADD or one REMOVE — rather than re-sending the full member
     * list. This is the delta path: a user joining or leaving a 10k-member
     * group produces a one-member request.
     */
    public PatchOpRequest toMembershipPatch(String userExternalId, boolean isAdd) {
        return isAdd
            ? membershipPatch(List.of(userExternalId), List.of())
            : membershipPatch(List.of(), List.of(userExternalId));
    }

    /**
     * Builds one PATCH for many membership changes: one {@code add} that lists
     * all added members, and one filtered {@code remove} for each removed
     * member.
     */
    static PatchOpRequest membershipPatch(List<String> addExternalIds, List<String> removeExternalIds) {
        var ops = new ArrayList<PatchRequestOperation>();
        if (!addExternalIds.isEmpty()) {
            var members = JsonNodeFactory.instance.arrayNode();
            addExternalIds.forEach(value -> members.add(Member.builder().value(value).build()));
            ops.add(ScimPatchOps.op(PatchOp.ADD, "members", members));
        }
        // RFC 7644 section 3.5.2.2: the filter path targets exactly this member.
        removeExternalIds.forEach(value ->
            ops.add(ScimPatchOps.op(PatchOp.REMOVE, "members[value eq \"" + value + "\"]", null)));
        return new PatchOpRequest(ops);
    }

}
