package sh.libre.scim.core;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jakarta.persistence.NoResultException;

import de.captaingoldfish.scim.sdk.client.ScimRequestBuilder;
import de.captaingoldfish.scim.sdk.client.builder.PatchBuilder;
import de.captaingoldfish.scim.sdk.common.constants.enums.PatchOp;
import de.captaingoldfish.scim.sdk.common.resources.Group;
import de.captaingoldfish.scim.sdk.common.resources.multicomplex.Member;
import de.captaingoldfish.scim.sdk.common.resources.complex.Meta;
import org.apache.commons.lang3.StringUtils;
import org.jboss.logging.Logger;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.utils.KeycloakModelUtils;
import sh.libre.scim.storage.ScimStorageProviderFactory;

public class GroupAdapter extends Adapter<GroupModel, Group> {

    private static final String GROUP_FILTER_PATTERN_NOTE = GroupAdapter.class.getName() + ".group-filter-pattern";

    private String displayName;
    private Set<String> members = new HashSet<String>();

    public GroupAdapter(KeycloakSession session, String componentId) {
        super(session, componentId, "Group", Logger.getLogger(GroupAdapter.class));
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
     * identified by the {@code group-subgroup-of} configuration setting, meaning the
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
     * <p><strong>Interaction with {@code group-filter}:</strong> when both
     * {@code group-subgroup-of} and {@code group-filter} are set, a group must
     * satisfy <em>both</em> conditions to be propagated. Each check contributes
     * independently to the {@code skip} flag via a logical OR.
     *
     * <p><strong>Membership note:</strong> when a group is excluded by this
     * filter, its membership changes are also suppressed on all paths.
     * Memberships skipped while the filter is active are <em>not</em>
     * backfilled automatically; a {@code sync-refresh} must be triggered
     * manually to reconcile missing memberships after the filter is changed.
     *
     * @param group the Keycloak group model being evaluated
     * @return {@code true} if the group should be skipped, {@code false} if it
     *         should be propagated
     */
    boolean skippedBySubgroupOf(GroupModel group) {
        var model = getModel();
        String container = model == null ? null : model.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF);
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
     * configured {@code group-filter} regular expression, meaning the group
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
     * {@code sync-refresh} must be triggered manually to reconcile missing
     * memberships.
     *
     * @param group the Keycloak group model being evaluated
     * @return {@code true} if the group should be skipped, {@code false} if it
     *         should be propagated
     */
    boolean skippedByGroupFilter(GroupModel group) {
        var model = getModel();
        String pattern = model == null ? null : model.get(ScimStorageProviderFactory.GROUP_FILTER);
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
        this.skip = StringUtils.equals(group.getFirstAttribute("scim-skip"), "true")
                || skippedByGroupFilter(group)
                || skippedBySubgroupOf(group);
        if (this.skip) {
            return;
        }
        this.members = session.users()
                .getGroupMembersStream(session.getContext().getRealm(), group)
                .map(x -> x.getId())
                .collect(Collectors.toSet());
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
        this.skip = StringUtils.equals(group.getFirstAttribute("scim-skip"), "true")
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
        if (members.size() > 0) {
            var groupMembers = new ArrayList<Member>();
            for (var member : members) {
                var groupMember = new Member();
                try {
                    var userMapping = this.query("findById", member, "User").getSingleResult();
                    groupMember.setValue(userMapping.getExternalId());
                    var ref = new URI(String.format("Users/%s", userMapping.getExternalId()));
                    groupMember.setRef(ref.toString());
                    groupMembers.add(groupMember);
                } catch (Exception e) {
                    LOGGER.error(e);
                }
            }
            group.setMembers(groupMembers);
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
    public PatchBuilder<Group> toPatchBuilder(ScimRequestBuilder scimRequestBuilder, String url) {
        // A group UPDATE (rename / sync-refresh) carries only the group's own
        // attributes — never the member list. Membership is maintained
        // independently by single-member GROUP_MEMBERSHIP delta PATCHes and the
        // federated-import diff, so re-asserting the whole member list here (a
        // per-member external-id lookup plus a full-list re-send on every rename)
        // is both wasteful and unnecessary.
        PatchBuilder<Group> patchBuilder = scimRequestBuilder.patch(url, Group.class);
        patchBuilder.addOperation()
            .path("displayName")
            .op(PatchOp.REPLACE)
            .value(displayName)
            .next()
            .op(PatchOp.REPLACE)
            .path("externalId")
            .value(id)
            .build();
        return patchBuilder;
    }

    /**
     * Builds a minimal single-member PATCH for a {@code GROUP_MEMBERSHIP}
     * change — one ADD or one REMOVE — rather than re-sending the full member
     * list as {@link #toPatchBuilder} does. This is the delta path: a user
     * joining or leaving a 10k-member group produces a one-member request.
     */
    public PatchBuilder<Group> toMembershipPatchBuilder(
            ScimRequestBuilder scimRequestBuilder,
            String url,
            String userExternalId,
            boolean isAdd) {
        var patchBuilder = scimRequestBuilder.patch(url, Group.class);
        if (isAdd) {
            patchBuilder.addOperation()
                .path("members")
                .op(PatchOp.ADD)
                .valueNodes(List.of(Member.builder().value(userExternalId).build()))
                .next()
                .build();
        } else {
            // RFC 7644 §3.5.2.2: filter path targets exactly this member.
            patchBuilder.addOperation()
                .path("members[value eq \"" + userExternalId + "\"]")
                .op(PatchOp.REMOVE)
                .next()
                .build();
        }
        return patchBuilder;
    }

}
