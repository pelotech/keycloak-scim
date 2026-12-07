package sh.libre.scim.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.component.ComponentModel;
import org.keycloak.connections.jpa.JpaConnectionProvider;
import org.keycloak.models.GroupModel;
import org.keycloak.models.KeycloakContext;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import sh.libre.scim.storage.ScimStorageProviderFactory;

/**
 * Unit tests for {@link GroupAdapter#skippedByGroupFilter(GroupModel)} and
 * the interaction of that filter with the {@code scim-skip} attribute in
 * {@link GroupAdapter#apply(GroupModel)} and
 * {@link GroupAdapter#applyForProvisioning(GroupModel)}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class GroupAdapterGroupFilterTest {

    private static final String COMPONENT_ID = "component-id";

    @Mock KeycloakSession session;
    @Mock KeycloakContext context;
    @Mock RealmModel realm;
    @Mock ComponentModel component;
    @Mock JpaConnectionProvider jpaConnectionProvider;
    @Mock EntityManager entityManager;

    private GroupAdapter adapter;

    @BeforeEach
    void setUp() {
        when(session.getContext()).thenReturn(context);
        when(context.getRealm()).thenReturn(realm);
        when(realm.getId()).thenReturn("realm-id");
        when(session.getProvider(JpaConnectionProvider.class)).thenReturn(jpaConnectionProvider);
        when(jpaConnectionProvider.getEntityManager()).thenReturn(entityManager);

        adapter = new GroupAdapter(session, COMPONENT_ID);
    }

    // -----------------------------------------------------------------------
    // skippedByGroupFilter — filter absent or blank
    // -----------------------------------------------------------------------

    @Test
    void noFilterNull_doesNotSkip() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn(null);

        assertThat(adapter.skippedByGroupFilter(groupNamed("engineering"))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void noFilterBlankOrWhitespace_doesNotSkip(String blank) {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn(blank);

        assertThat(adapter.skippedByGroupFilter(groupNamed("engineering"))).isFalse();
    }

    @Test
    void nullComponent_doesNotSkip() {
        // getModel() returns null when the component has been removed.
        when(realm.getComponent(COMPONENT_ID)).thenReturn(null);

        assertThat(adapter.skippedByGroupFilter(groupNamed("engineering"))).isFalse();
    }

    // -----------------------------------------------------------------------
    // skippedByGroupFilter — exact full-match semantics
    // -----------------------------------------------------------------------

    @Test
    void exactMatch_doesNotSkip() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("engineering");

        assertThat(adapter.skippedByGroupFilter(groupNamed("engineering"))).isFalse();
    }

    @Test
    void noMatchDifferentName_skips() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("engineering");

        assertThat(adapter.skippedByGroupFilter(groupNamed("ops"))).isTrue();
    }

    @Test
    void substringIsNotAFullMatch_skips() {
        // "eng" does NOT fully match "engineering" with String.matches semantics.
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("eng");

        assertThat(adapter.skippedByGroupFilter(groupNamed("engineering"))).isTrue();
    }

    @Test
    void suffixPatternMatchesPrefix_doesNotSkip() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("engineering.*");

        assertThat(adapter.skippedByGroupFilter(groupNamed("engineering-leads"))).isFalse();
    }

    @Test
    void suffixPatternDoesNotMatchUnrelatedName_skips() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("engineering.*");

        assertThat(adapter.skippedByGroupFilter(groupNamed("ops-leads"))).isTrue();
    }

    @Test
    void anchoredAlternation_matchesFirstBranch_doesNotSkip() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("^(eng|ops).*");

        assertThat(adapter.skippedByGroupFilter(groupNamed("engineering"))).isFalse();
    }

    @Test
    void anchoredAlternation_matchesSecondBranch_doesNotSkip() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("^(eng|ops).*");

        assertThat(adapter.skippedByGroupFilter(groupNamed("ops-leads"))).isFalse();
    }

    @Test
    void anchoredAlternation_noMatch_skips() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("^(eng|ops).*");

        assertThat(adapter.skippedByGroupFilter(groupNamed("finance"))).isTrue();
    }

    @Test
    void patternWithLeadingAndTrailingWhitespace_isTrimmedBeforeMatching() {
        // The implementation trims the pattern before calling matches().
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("  engineering  ");

        assertThat(adapter.skippedByGroupFilter(groupNamed("engineering"))).isFalse();
    }

    // -----------------------------------------------------------------------
    // skippedByGroupFilter — compiled-pattern caching on the component model
    // -----------------------------------------------------------------------

    @Test
    void groupFilterPattern_reusedAcrossGroupsAndAdapters() {
        var model = spy(new ComponentModel());
        model.put(ScimStorageProviderFactory.GROUP_FILTER, "team-.*");
        when(realm.getComponent(COMPONENT_ID)).thenReturn(model);

        assertThat(adapter.skippedByGroupFilter(groupNamed("team-alpha"))).isFalse();
        assertThat(adapter.skippedByGroupFilter(groupNamed("engineering"))).isTrue();
        var anotherAdapter = new GroupAdapter(session, COMPONENT_ID);
        assertThat(anotherAdapter.skippedByGroupFilter(groupNamed("team-beta"))).isFalse();

        verify(model, times(1)).setNote(anyString(), any(Pattern.class));
    }

    @Test
    void groupFilterPattern_configurationChange_recompiles() {
        var model = spy(new ComponentModel());
        model.put(ScimStorageProviderFactory.GROUP_FILTER, "team-.*");
        when(realm.getComponent(COMPONENT_ID)).thenReturn(model);

        assertThat(adapter.skippedByGroupFilter(groupNamed("team-alpha"))).isFalse();
        model.put(ScimStorageProviderFactory.GROUP_FILTER, "ops-.*");
        assertThat(adapter.skippedByGroupFilter(groupNamed("team-alpha"))).isTrue();
        assertThat(adapter.skippedByGroupFilter(groupNamed("ops-alpha"))).isFalse();

        verify(model, times(2)).setNote(anyString(), any(Pattern.class));
    }

    @Test
    void groupFilterPattern_whitespaceOnlyChange_reusesCompiledPattern() {
        var model = spy(new ComponentModel());
        model.put(ScimStorageProviderFactory.GROUP_FILTER, "team-.*");
        when(realm.getComponent(COMPONENT_ID)).thenReturn(model);

        assertThat(adapter.skippedByGroupFilter(groupNamed("team-alpha"))).isFalse();
        model.put(ScimStorageProviderFactory.GROUP_FILTER, "  team-.*  ");
        assertThat(adapter.skippedByGroupFilter(groupNamed("team-beta"))).isFalse();

        verify(model, times(1)).setNote(anyString(), any(Pattern.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void groupFilterPattern_blankSetting_ignoresCachedPattern(String blank) {
        var model = spy(new ComponentModel());
        model.put(ScimStorageProviderFactory.GROUP_FILTER, "team-.*");
        when(realm.getComponent(COMPONENT_ID)).thenReturn(model);

        assertThat(adapter.skippedByGroupFilter(groupNamed("engineering"))).isTrue();
        model.put(ScimStorageProviderFactory.GROUP_FILTER, blank);
        assertThat(adapter.skippedByGroupFilter(groupNamed("engineering"))).isFalse();
        model.getConfig().remove(ScimStorageProviderFactory.GROUP_FILTER);
        assertThat(adapter.skippedByGroupFilter(groupNamed("engineering"))).isFalse();

        verify(model, times(1)).setNote(anyString(), any(Pattern.class));
    }

    @Test
    void groupFilterPattern_replacementModel_compilesItsOwnPattern() {
        var model = spy(new ComponentModel());
        model.put(ScimStorageProviderFactory.GROUP_FILTER, "team-.*");
        when(realm.getComponent(COMPONENT_ID)).thenReturn(model);
        assertThat(adapter.skippedByGroupFilter(groupNamed("team-alpha"))).isFalse();

        var replacement = spy(new ComponentModel(model));
        when(realm.getComponent(COMPONENT_ID)).thenReturn(replacement);
        assertThat(adapter.skippedByGroupFilter(groupNamed("team-beta"))).isFalse();

        verify(model, times(1)).setNote(anyString(), any(Pattern.class));
        verify(replacement, times(1)).setNote(anyString(), any(Pattern.class));
    }

    @Test
    void groupFilterPattern_invalidChange_throwsInsteadOfUsingCachedPattern() {
        var model = spy(new ComponentModel());
        model.put(ScimStorageProviderFactory.GROUP_FILTER, "team-.*");
        when(realm.getComponent(COMPONENT_ID)).thenReturn(model);
        assertThat(adapter.skippedByGroupFilter(groupNamed("team-alpha"))).isFalse();

        model.put(ScimStorageProviderFactory.GROUP_FILTER, "[");
        assertThatThrownBy(() -> adapter.skippedByGroupFilter(groupNamed("team-alpha")))
            .isInstanceOf(PatternSyntaxException.class);

        verify(model, times(1)).setNote(anyString(), any(Pattern.class));
    }

    // -----------------------------------------------------------------------
    // apply(GroupModel) — filter integrated with scim-skip
    // -----------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"scim-skip", "group-filter", "group-subgroup-of"})
    void apply_excludedGroup_doesNotReadMembers(String exclusion) {
        var model = new ComponentModel();
        when(realm.getComponent(COMPONENT_ID)).thenReturn(model);
        var group = groupNamedWithSkip("engineering", null);
        when(group.getId()).thenReturn("group-id");
        switch (exclusion) {
            case "scim-skip" -> when(group.getFirstAttribute("scim-skip")).thenReturn("true");
            case "group-filter" -> model.put(ScimStorageProviderFactory.GROUP_FILTER, "team-.*");
            case "group-subgroup-of" -> model.put(ScimStorageProviderFactory.GROUP_SUBGROUP_OF, "Customers");
        }

        adapter.apply(group);

        assertThat(adapter.skip).isTrue();
        assertThat(adapter.getId()).isEqualTo("group-id");
        assertThat(adapter.getDisplayName()).isEqualTo("engineering");
        verify(session, never()).users();
    }

    @Test
    void apply_filterMatches_skipIsFalse() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("team-.*");

        var group = groupNamedWithSkip("team-alpha", null);
        when(session.users()).thenReturn(org.mockito.Mockito.mock(
                org.keycloak.models.UserProvider.class));
        when(session.users().getGroupMembersStream(realm, group))
                .thenReturn(java.util.stream.Stream.empty());

        adapter.apply(group);

        assertThat(adapter.skip).isFalse();
    }

    @Test
    void apply_filterDoesNotMatch_skipIsTrue() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("team-.*");

        var group = groupNamedWithSkip("engineering", null);
        when(session.users()).thenReturn(org.mockito.Mockito.mock(
                org.keycloak.models.UserProvider.class));
        when(session.users().getGroupMembersStream(realm, group))
                .thenReturn(java.util.stream.Stream.empty());

        adapter.apply(group);

        assertThat(adapter.skip).isTrue();
    }

    @Test
    void apply_scimSkipTrue_skipIsTrue_evenWhenFilterMatches() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("engineering");

        var group = groupNamedWithSkip("engineering", "true");
        when(session.users()).thenReturn(org.mockito.Mockito.mock(
                org.keycloak.models.UserProvider.class));
        when(session.users().getGroupMembersStream(realm, group))
                .thenReturn(java.util.stream.Stream.empty());

        adapter.apply(group);

        assertThat(adapter.skip).isTrue();
    }

    @Test
    void apply_scimSkipTrue_filterDoesNotMatch_skipIsTrue() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("engineering");

        var group = groupNamedWithSkip("ops", "true");
        when(session.users()).thenReturn(org.mockito.Mockito.mock(
                org.keycloak.models.UserProvider.class));
        when(session.users().getGroupMembersStream(realm, group))
                .thenReturn(java.util.stream.Stream.empty());

        adapter.apply(group);

        assertThat(adapter.skip).isTrue();
    }

    // -----------------------------------------------------------------------
    // applyForProvisioning(GroupModel) — filter integrated with scim-skip
    // -----------------------------------------------------------------------

    @Test
    void applyForProvisioning_filterMatches_skipIsFalse() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("team-.*");

        var group = groupNamedWithSkip("team-alpha", null);
        adapter.applyForProvisioning(group);

        assertThat(adapter.skip).isFalse();
    }

    @Test
    void applyForProvisioning_filterDoesNotMatch_skipIsTrue() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("team-.*");

        var group = groupNamedWithSkip("engineering", null);
        adapter.applyForProvisioning(group);

        assertThat(adapter.skip).isTrue();
    }

    @Test
    void applyForProvisioning_scimSkipTrue_skipIsTrue_evenWhenFilterMatches() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("engineering");

        var group = groupNamedWithSkip("engineering", "true");
        adapter.applyForProvisioning(group);

        assertThat(adapter.skip).isTrue();
    }

    // -----------------------------------------------------------------------
    // skippedBySubgroupOf — filter absent or blank
    // -----------------------------------------------------------------------

    @Test
    void subgroupOf_noSettingNull_doesNotSkip() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn(null);

        assertThat(adapter.skippedBySubgroupOf(groupNamed("any-group"))).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void subgroupOf_blankOrWhitespace_doesNotSkip(String blank) {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn(blank);

        assertThat(adapter.skippedBySubgroupOf(groupNamed("any-group"))).isFalse();
    }

    @Test
    void subgroupOf_nullComponent_doesNotSkip() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(null);

        assertThat(adapter.skippedBySubgroupOf(groupNamed("any-group"))).isFalse();
    }

    // -----------------------------------------------------------------------
    // skippedBySubgroupOf — ancestry matching
    // -----------------------------------------------------------------------

    @Test
    void subgroupOf_directChild_doesNotSkip() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn("Customers");

        var parent = groupNamed("Customers");
        var child = groupNamedWithParent("acme-corp", parent);

        assertThat(adapter.skippedBySubgroupOf(child)).isFalse();
    }

    @Test
    void subgroupOf_grandchild_doesNotSkip() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn("Customers");

        var grandparent = groupNamed("Customers");
        var parent = groupNamedWithParent("acme-corp", grandparent);
        var grandchild = groupNamedWithParent("acme-corp-admins", parent);

        assertThat(adapter.skippedBySubgroupOf(grandchild)).isFalse();
    }

    @Test
    void subgroupOf_deepDescendant_doesNotSkip() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn("Customers");

        var root = groupNamed("Customers");
        var level1 = groupNamedWithParent("acme-corp", root);
        var level2 = groupNamedWithParent("acme-corp-eu", level1);
        var level3 = groupNamedWithParent("acme-corp-eu-admins", level2);

        assertThat(adapter.skippedBySubgroupOf(level3)).isFalse();
    }

    @Test
    void subgroupOf_noMatchingAncestor_skips() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn("Customers");

        var parent = groupNamed("RBAC-Groups");
        var child = groupNamedWithParent("rbac-admins", parent);

        assertThat(adapter.skippedBySubgroupOf(child)).isTrue();
    }

    @Test
    void subgroupOf_topLevelGroupWithNoParent_skips() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn("Customers");

        // groupNamed() does not stub getParent() → Mockito default is null → top-level
        assertThat(adapter.skippedBySubgroupOf(groupNamed("some-top-level-group"))).isTrue();
    }

    @Test
    void subgroupOf_containerGroupItself_skips() {
        // The named container group itself must NOT be propagated; traversal
        // starts from getParent(), so the group's own name is never checked.
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn("Customers");

        // Group's own name matches the setting, but it has no parent → skipped.
        assertThat(adapter.skippedBySubgroupOf(groupNamed("Customers"))).isTrue();
    }

    @Test
    void subgroupOf_whitespaceIsTrimmed_doesNotSkip() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn("  Customers  ");

        var parent = groupNamed("Customers");
        var child = groupNamedWithParent("acme-corp", parent);

        assertThat(adapter.skippedBySubgroupOf(child)).isFalse();
    }

    // -----------------------------------------------------------------------
    // skippedBySubgroupOf — absolute path matching
    // -----------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"/customers/customer1", "  /customers/customer1  "})
    void subgroupOfPath_descendantsOnly_doesNotSkip(String path) {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn(path);

        var root = groupNamed("customers");
        var container = groupNamedWithParent("customer1", root);
        var child = groupNamedWithParent("team-a", container);
        var grandchild = groupNamedWithParent("subteam", child);

        assertThat(adapter.skippedBySubgroupOf(child)).isFalse();
        assertThat(adapter.skippedBySubgroupOf(grandchild)).isFalse();
        assertThat(adapter.skippedBySubgroupOf(container)).isTrue();
        assertThat(adapter.skippedBySubgroupOf(root)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/other/customer1", "/customer1", "/customers/customer", "/customers/customer10",
        "/Customers/customer1", "/customers/customer1/", "/customers/customer1/team-a", "/"})
    void subgroupOfPath_requiresExactAncestorPath(String path) {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn(path);

        var container = groupNamedWithParent("customer1", groupNamed("customers"));
        var child = groupNamedWithParent("team-a", container);

        assertThat(adapter.skippedBySubgroupOf(child)).isTrue();
    }

    @Test
    void subgroupOfPath_doesNotMatchNestedSuffix() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn("/customers/customer1");

        var customers = groupNamedWithParent("customers", groupNamed("other"));
        var container = groupNamedWithParent("customer1", customers);

        assertThat(adapter.skippedBySubgroupOf(groupNamedWithParent("team-a", container))).isTrue();
    }

    @Test
    void subgroupOfPath_topLevelContainer_doesNotSkipDescendant() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn("/customers");

        assertThat(adapter.skippedBySubgroupOf(groupNamedWithParent("team-a", groupNamed("customers"))))
            .isFalse();
    }

    @Test
    void subgroupOfName_matchesNestedContainerInAnyBranch() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn("customer1");

        var container = groupNamedWithParent("customer1", groupNamed("other"));

        assertThat(adapter.skippedBySubgroupOf(groupNamedWithParent("team-a", container))).isFalse();
    }

    // -----------------------------------------------------------------------
    // apply/applyForProvisioning — subgroup-of integrated with group-filter
    // -----------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"Customers", "/Customers"})
    void apply_descendantPassesBothFilters_skipIsFalse(String container) {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("acme-.*");
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn(container);

        var parent = groupNamed("Customers");
        var child = groupNamedWithParentAndSkip("acme-corp", parent, null);

        when(session.users()).thenReturn(org.mockito.Mockito.mock(org.keycloak.models.UserProvider.class));
        when(session.users().getGroupMembersStream(realm, child)).thenReturn(java.util.stream.Stream.empty());

        adapter.apply(child);

        assertThat(adapter.skip).isFalse();
    }

    @Test
    void apply_descendantPassesSubgroupButFailsNameFilter_skipIsTrue() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("acme-.*");
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn("Customers");

        var parent = groupNamed("Customers");
        // Name does not match "acme-.*"
        var child = groupNamedWithParentAndSkip("globex-corp", parent, null);

        when(session.users()).thenReturn(org.mockito.Mockito.mock(org.keycloak.models.UserProvider.class));
        when(session.users().getGroupMembersStream(realm, child)).thenReturn(java.util.stream.Stream.empty());

        adapter.apply(child);

        assertThat(adapter.skip).isTrue();
    }

    @Test
    void apply_notDescendant_skipIsTrue_evenWhenNameFilterMatches() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn("acme-.*");
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn("Customers");

        // name matches "acme-.*" but is under RBAC-Groups, not Customers
        var parent = groupNamed("RBAC-Groups");
        var child = groupNamedWithParentAndSkip("acme-rbac", parent, null);

        when(session.users()).thenReturn(org.mockito.Mockito.mock(org.keycloak.models.UserProvider.class));
        when(session.users().getGroupMembersStream(realm, child)).thenReturn(java.util.stream.Stream.empty());

        adapter.apply(child);

        assertThat(adapter.skip).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Customers", "/Customers"})
    void applyForProvisioning_descendant_skipIsFalse(String container) {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn(null);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn(container);

        var parent = groupNamed("Customers");
        var child = groupNamedWithParentAndSkip("acme-corp", parent, null);

        adapter.applyForProvisioning(child);

        assertThat(adapter.skip).isFalse();
    }

    @Test
    void applyForProvisioning_notDescendant_skipIsTrue() {
        when(realm.getComponent(COMPONENT_ID)).thenReturn(component);
        when(component.get(ScimStorageProviderFactory.GROUP_FILTER)).thenReturn(null);
        when(component.get(ScimStorageProviderFactory.GROUP_SUBGROUP_OF)).thenReturn("Customers");

        var child = groupNamedWithParentAndSkip("rbac-admins", groupNamed("RBAC-Groups"), null);

        adapter.applyForProvisioning(child);

        assertThat(adapter.skip).isTrue();
    }

    // -----------------------------------------------------------------------
    // helpers
    // -----------------------------------------------------------------------

    private GroupModel groupNamed(String name) {
        return groupNamedWithSkip(name, null);
    }

    private GroupModel groupNamedWithSkip(String name, String scimSkip) {
        var group = org.mockito.Mockito.mock(GroupModel.class);
        when(group.getId()).thenReturn("grp-" + name);
        when(group.getName()).thenReturn(name);
        when(group.getFirstAttribute("scim-skip")).thenReturn(scimSkip);
        // getParent() left unstubbed → Mockito default null → top-level group
        return group;
    }

    private GroupModel groupNamedWithParent(String name, GroupModel parent) {
        return groupNamedWithParentAndSkip(name, parent, null);
    }

    private GroupModel groupNamedWithParentAndSkip(String name, GroupModel parent, String scimSkip) {
        var group = org.mockito.Mockito.mock(GroupModel.class);
        when(group.getId()).thenReturn("grp-" + name);
        when(group.getName()).thenReturn(name);
        when(group.getFirstAttribute("scim-skip")).thenReturn(scimSkip);
        when(group.getParent()).thenReturn(parent);
        return group;
    }
}
