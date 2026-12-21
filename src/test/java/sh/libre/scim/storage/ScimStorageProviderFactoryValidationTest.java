package sh.libre.scim.storage;

import sh.libre.scim.config.ScimSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.component.ComponentValidationException;
import org.keycloak.models.GroupModel;
import org.keycloak.models.GroupProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ScimStorageProviderFactoryValidationTest {
    // The validator still checks the old keys.
    private static final String OLD_GROUP_FILTER = "group-filter";
    private static final String OLD_GROUP_SUBGROUP_OF = "group-subgroup-of";


    private static final String CUSTOM = "urn:example:custom:2.0:User";

    private ComponentModel modelWith(List<String> mappings) {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-mode", "NONE");
        config.put("user-extension-mappings", mappings);
        model.setConfig(config);
        model.setId("comp");
        return model;
    }

    private void validate(ComponentModel model, GroupModel... groups) {
        var session = mock(KeycloakSession.class);
        var realm = mock(RealmModel.class);
        var groupProvider = mock(GroupProvider.class);
        when(session.groups()).thenReturn(groupProvider);
        when(groupProvider.getGroupsStream(realm)).thenAnswer(invocation -> Stream.of(groups));
        when(realm.getComponentsStream()).thenReturn(Stream.empty());
        new ScimStorageProviderFactory().validateConfiguration(session, realm, model);
    }

    @Test
    void emptyMappings_passes() {
        assertThatCode(() -> validate(modelWith(List.of())))
            .doesNotThrowAnyException();
    }

    @Test
    void validConfig_passes() {
        assertThatCode(() -> validate(modelWith(List.of("dept = " + CUSTOM + ":department"))))
            .doesNotThrowAnyException();
    }

    @Test
    void malformedRow_throwsComponentValidationException() {
        assertThatThrownBy(() -> validate(modelWith(List.of("no-equals-here"))))
            .isInstanceOf(ComponentValidationException.class);
    }

    @Test
    void unknownType_throwsComponentValidationException() {
        assertThatThrownBy(() -> validate(modelWith(List.of("x = " + CUSTOM + ":y ; type=complex"))))
            .isInstanceOf(ComponentValidationException.class);
    }

    // --- rollback-strategy + bulk-enabled incompatibility ---

    private ComponentModel modelWithRollbackAndBulk(String rollbackStrategy, boolean bulkEnabled) {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle("auth-mode", "NONE");
        config.put("user-extension-mappings", List.of());
        if (rollbackStrategy != null) {
            config.putSingle("rollback-strategy", rollbackStrategy);
        }
        config.putSingle("bulk-enabled", String.valueOf(bulkEnabled));
        model.setConfig(config);
        model.setId("comp-rollback");
        return model;
    }

    @Test
    void rollbackAlways_withBulkEnabled_throwsComponentValidationException() {
        assertThatThrownBy(() -> validate(modelWithRollbackAndBulk("always", true)))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("rollback-strategy=always")
            .hasMessageContaining("bulk-enabled");
    }

    @Test
    void rollbackCriticalOnly_withBulkEnabled_throwsComponentValidationException() {
        assertThatThrownBy(() -> validate(modelWithRollbackAndBulk("critical-only", true)))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("rollback-strategy=critical-only")
            .hasMessageContaining("bulk-enabled");
    }

    @Test
    void rollbackNever_withBulkEnabled_passes() {
        assertThatCode(() -> validate(modelWithRollbackAndBulk("never", true)))
            .doesNotThrowAnyException();
    }

    @Test
    void rollbackAlways_withBulkDisabled_passes() {
        assertThatCode(() -> validate(modelWithRollbackAndBulk("always", false)))
            .doesNotThrowAnyException();
    }

    // --- sync-page-size + sync-page-max-seconds ---

    private ComponentModel modelWithPaging(String pageSize, String pageMaxSeconds) {
        var model = modelWith(List.of());
        if (pageSize != null) {
            model.getConfig().putSingle("sync-page-size", pageSize);
        }
        if (pageMaxSeconds != null) {
            model.getConfig().putSingle("sync-page-max-seconds", pageMaxSeconds);
        }
        return model;
    }

    @Test
    void pagingUnset_passes() {
        assertThatCode(() -> validate(modelWithPaging(null, null))).doesNotThrowAnyException();
    }

    @Test
    void pagingPositive_passes() {
        assertThatCode(() -> validate(modelWithPaging("50", "45"))).doesNotThrowAnyException();
    }

    @Test
    void pagingPositive_leavesConfigValuesUnchanged() {
        var model = modelWithPaging("50", "45");

        validate(model);

        assertThat(model.getConfig().getFirst("sync-page-size")).isEqualTo("50");
        assertThat(model.getConfig().getFirst("sync-page-max-seconds")).isEqualTo("45");
    }

    @Test
    void pageSize_leadingPlus_isAccepted() {
        assertThatCode(() -> validate(modelWithPaging("+5", null))).doesNotThrowAnyException();
    }

    @Test
    void pageMaxSeconds_leadingPlus_isAccepted() {
        assertThatCode(() -> validate(modelWithPaging(null, "+5"))).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "abc", "2.5"})
    void importPageSize_notAPositiveWholeNumber_isRejected(String value) {
        var model = modelWith(List.of());
        model.getConfig().putSingle("sync-import-page-size", value);

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("sync-import-page-size");
    }

    @Test
    void importPageSize_positive_passes() {
        var model = modelWith(List.of());
        model.getConfig().putSingle("sync-import-page-size", "25");

        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "0", "-1", "abc", " 5", "2.5", "1_000", "50\n", "99999999999999999999"})
    void pageSize_notAPositiveWholeNumber_isRejected(String value) {
        assertThatThrownBy(() -> validate(modelWithPaging(value, null)))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("sync-page-size");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "0", "-1", "abc", " 5", "2.5", "1_000", "50\n", "99999999999999999999"})
    void pageMaxSeconds_notAPositiveWholeNumber_isRejected(String value) {
        assertThatThrownBy(() -> validate(modelWithPaging(null, value)))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("sync-page-max-seconds");
    }

    @Test
    void pageSize_controlCharacterInValue_isNotInMessage() {
        assertThatThrownBy(() -> validate(modelWithPaging("50\n", null)))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageNotContaining("\n");
    }

    @Test
    void pageSize_longValue_isTruncatedInMessage() {
        String longValue = "x".repeat(200);

        assertThatThrownBy(() -> validate(modelWithPaging(longValue, null)))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("x".repeat(40) + "...")
            .hasMessageNotContaining("x".repeat(41));
    }

    // --- reading a page setting, which validation cannot guarantee ---

    private ComponentModel modelWithExportPageSize(String value, String unused) {
        var model = modelWith(List.of());
        if (value != null) {
            model.getConfig().putSingle(ScimSettings.SYNC_EXPORT_PAGE_SIZE, value);
        }
        return model;
    }

    @Test
    void anUnsetPageSettingReadsAsItsDefault() {
        var model = modelWithExportPageSize(null, null);

        assertThat(ScimSettings.of(model).syncExportPageSize()).isEqualTo(50);
    }

    @Test
    void aStoredPageSettingIsRead() {
        var model = modelWithExportPageSize("200", null);

        assertThat(ScimSettings.of(model).syncExportPageSize()).isEqualTo(200);
    }

    /**
     * The same values the validator rejects. A value that cannot be saved must
     * not be usable either, or a realm import would run with a setting the
     * admin console refuses.
     */
    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "0", "-1", "abc", " 5", "2.5", "1_000", "50\n", "99999999999999999999"})
    void aPageSettingTheValidatorRejectsReadsAsItsDefault(String value) {
        var model = modelWithExportPageSize(value, null);

        assertThat(ScimSettings.of(model).syncExportPageSize()).isEqualTo(50);
    }

    @Test
    void aPageSettingWithALeadingPlusIsRead() {
        var model = modelWithExportPageSize("+5", null);

        assertThat(ScimSettings.of(model).syncExportPageSize()).isEqualTo(5);
    }

    // --- delete-mode ---

    private ComponentModel modelWithDeleteMode(String deleteMode) {
        var model = modelWith(List.of());
        model.getConfig().putSingle("delete-mode", deleteMode);
        return model;
    }

    private ComponentModel modelWithUsersRemoval(String value) {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.USERS_REMOVAL, value);
        return model;
    }

    @Test
    void deleteModeUnset_passes() {
        assertThatCode(() -> validate(modelWith(List.of()))).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"delete", "deactivate"})
    void deleteModeKnownValue_passes(String value) {
        assertThatCode(() -> validate(modelWithDeleteMode(value))).doesNotThrowAnyException();
    }

    /**
     * The client reads any value other than "deactivate" as delete. So a typo
     * would hard-delete users when the operator asked for deactivation.
     */
    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "Deactivate", "DELETE", "deactivated", " deactivate", "deactivate\n", "disable"})
    void deleteModeUnknownValue_isRejected(String value) {
        assertThatThrownBy(() -> validate(modelWithDeleteMode(value)))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("delete-mode");
    }

    @Test
    void deleteModeControlCharacterInValue_isNotInMessage() {
        assertThatThrownBy(() -> validate(modelWithDeleteMode("deactivate\n")))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageNotContaining("\n");
    }

    // --- reading delete-mode, which validation cannot guarantee ---

    @Test
    void anUnsetDeleteModeReadsAsDeactivate() {
        assertThat(ScimSettings.of(modelWith(List.of())).usersRemoval()).isEqualTo("deactivate");
    }

    @ParameterizedTest
    @ValueSource(strings = {"delete", "deactivate"})
    void aKnownDeleteModeIsRead(String value) {
        assertThat(ScimSettings.of(modelWithUsersRemoval(value)).usersRemoval()).isEqualTo(value);
    }

    /** A realm import skips the validator. A bad value must not hard-delete users. */
    @ParameterizedTest
    @ValueSource(strings = {"", "Delete", "DELETE", " delete", "deleted"})
    void anUnknownDeleteModeReadsAsDeactivate(String value) {
        assertThat(ScimSettings.of(modelWithUsersRemoval(value)).usersRemoval()).isEqualTo("deactivate");
    }

    @Test
    void theAdminConsoleDefaultIsDeactivate() {
        var property = new ScimStorageProviderFactory().getConfigProperties().stream()
            .filter(p -> ScimSettings.USERS_REMOVAL.equals(p.getName()))
            .findFirst().orElseThrow();
        assertThat(property.getDefaultValue()).isEqualTo("deactivate");
    }

    // --- group-filter validation ---

    private GroupModel groupNamed(String name) {
        var group = mock(GroupModel.class);
        when(group.getName()).thenReturn(name);
        return group;
    }

    private ComponentModel modelWithGroupFilter(String pattern) {
        var model = modelWith(List.of());
        if (pattern != null) {
            model.getConfig().putSingle(OLD_GROUP_FILTER, pattern);
        }
        return model;
    }

    @Test
    void groupFilterAbsent_passes() {
        assertThatCode(() -> validate(modelWithGroupFilter(null)))
            .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void groupFilterBlankOrWhitespace_passes(String blank) {
        assertThatCode(() -> validate(modelWithGroupFilter(blank)))
            .doesNotThrowAnyException();
    }

    @Test
    void groupFilterValidRegex_passes() {
        assertThatCode(() -> validate(modelWithGroupFilter("engineering.*"),
            groupNamed("finance"), groupNamed("engineering-leads")))
            .doesNotThrowAnyException();
    }

    @Test
    void groupFilterValidAlternation_passes() {
        assertThatCode(() -> validate(modelWithGroupFilter("^(eng|ops).*"), groupNamed("ops-leads")))
            .doesNotThrowAnyException();
    }

    @Test
    void groupFilterExactName_passes() {
        assertThatCode(() -> validate(modelWithGroupFilter("engineering"), groupNamed("engineering")))
            .doesNotThrowAnyException();
    }

    @Test
    void groupFilterSurroundingWhitespace_isTrimmed() {
        assertThatCode(() -> validate(modelWithGroupFilter("  engineering  "), groupNamed("engineering")))
            .doesNotThrowAnyException();
    }

    @Test
    void groupFilterMatchingNestedGroup_passes() {
        var parent = groupNamed("departments");
        var child = groupNamed("engineering");
        when(child.getParent()).thenReturn(parent);

        assertThatCode(() -> validate(modelWithGroupFilter("engineering"), parent, child))
            .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"engineering", "engineering.*", "Engineering"})
    void groupFilterNoMatchingGroup_throwsComponentValidationException(String pattern) {
        assertThatThrownBy(() -> validate(modelWithGroupFilter(pattern), groupNamed("uk-engineering")))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(OLD_GROUP_FILTER)
            .hasMessageContaining("does not match any existing group in this realm");
    }

    @Test
    void groupFilterEmptyRealm_throwsComponentValidationException() {
        assertThatThrownBy(() -> validate(modelWithGroupFilter("engineering.*")))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("Create or import a matching group first");
    }

    @Test
    void groupFilterInvalidRegex_throwsComponentValidationException() {
        assertThatThrownBy(() -> validate(modelWithGroupFilter("[unclosed")))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(OLD_GROUP_FILTER);
    }

    @Test
    void groupFilterInvalidRegex_messageContainsPatternSyntaxDetail() {
        assertThatThrownBy(() -> validate(modelWithGroupFilter("(*invalid)")))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("valid Java regular expression");
    }

    // --- group-subgroup-of validation ---

    private ComponentModel modelWithSubgroupOf(String name) {
        var model = modelWith(List.of());
        if (name != null) {
            model.getConfig().putSingle(OLD_GROUP_SUBGROUP_OF, name);
        }
        return model;
    }

    @Test
    void subgroupOfAbsent_passes() {
        assertThatCode(() -> validate(modelWithSubgroupOf(null)))
            .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void subgroupOfBlankOrWhitespace_passes(String blank) {
        assertThatCode(() -> validate(modelWithSubgroupOf(blank)))
            .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"engineering", "  engineering  "})
    void subgroupOfExactName_passes(String name) {
        assertThatCode(() -> validate(modelWithSubgroupOf(name), groupNamed("engineering")))
            .doesNotThrowAnyException();
    }

    @Test
    void subgroupOfMatchingNestedGroup_passes() {
        var parent = groupNamed("departments");
        var child = groupNamed("engineering");
        when(child.getParent()).thenReturn(parent);

        assertThatCode(() -> validate(modelWithSubgroupOf("engineering"), parent, child))
            .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "Engineering", "eng", "engineering.*"})
    void subgroupOfNoExactMatch_throwsComponentValidationException(String name) {
        assertThatThrownBy(() -> validate(modelWithSubgroupOf(name), groupNamed("engineering")))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(OLD_GROUP_SUBGROUP_OF)
            .hasMessageContaining("does not match any existing group in this realm");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/customers/customer1", "  /customers/customer1  ", "/customers"})
    void subgroupOfExactPath_passes(String path) {
        var parent = groupNamed("customers");
        var container = groupNamed("customer1");
        when(container.getParent()).thenReturn(parent);

        assertThatCode(() -> validate(modelWithSubgroupOf(path), parent, container))
            .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/other/customer1", "/customer1", "/customers/customer", "/customers/customer10",
        "/Customers/customer1", "/customers/customer1/", "/"})
    void subgroupOfNonmatchingPath_throwsComponentValidationException(String path) {
        var parent = groupNamed("customers");
        var container = groupNamed("customer1");
        when(container.getParent()).thenReturn(parent);

        assertThatThrownBy(() -> validate(modelWithSubgroupOf(path), parent, container))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(OLD_GROUP_SUBGROUP_OF);
    }

    @Test
    void subgroupOfPath_doesNotMatchNestedSuffix() {
        var root = groupNamed("other");
        var parent = groupNamed("customers");
        var container = groupNamed("customer1");
        when(parent.getParent()).thenReturn(root);
        when(container.getParent()).thenReturn(parent);

        assertThatThrownBy(() -> validate(modelWithSubgroupOf("/customers/customer1"), root, parent, container))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(OLD_GROUP_SUBGROUP_OF);
    }

    @Test
    void subgroupOfRegexCharacters_areLiteral() {
        assertThatCode(() -> validate(modelWithSubgroupOf("[engineering]"), groupNamed("[engineering]")))
            .doesNotThrowAnyException();
    }

    @Test
    void subgroupOfEmptyRealm_throwsComponentValidationException() {
        assertThatThrownBy(() -> validate(modelWithSubgroupOf("engineering")))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(OLD_GROUP_SUBGROUP_OF)
            .hasMessageContaining("Create or import a matching group first");
    }

    @Test
    void bothGroupFiltersMatching_passes() {
        var model = modelWithSubgroupOf("departments");
        model.getConfig().putSingle(OLD_GROUP_FILTER, "engineering.*");

        assertThatCode(() -> validate(model, groupNamed("departments"), groupNamed("engineering")))
            .doesNotThrowAnyException();
    }

    @Test
    void matchingGroupFilterDoesNotBypassMissingSubgroupOf() {
        var model = modelWithSubgroupOf("departments");
        model.getConfig().putSingle(OLD_GROUP_FILTER, "engineering.*");

        assertThatThrownBy(() -> validate(model, groupNamed("engineering")))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(OLD_GROUP_SUBGROUP_OF);
    }

    @Test
    void groupFilterPropertyIsRegistered() {
        var property = new ScimStorageProviderFactory().getConfigProperties().stream()
            .filter(p -> ScimSettings.GROUPS_NAME_REGEX.equals(p.getName()))
            .findFirst();
        assertThat(property).isPresent();
        assertThat(property.get().getType()).isEqualTo(org.keycloak.provider.ProviderConfigProperty.STRING_TYPE);
    }
}
