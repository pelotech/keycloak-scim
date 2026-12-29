package sh.libre.scim.storage;

import sh.libre.scim.config.NodeSettings;
import sh.libre.scim.config.ScimSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.component.ComponentValidationException;
import org.keycloak.models.GroupModel;
import org.keycloak.models.GroupProvider;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.RoleModel;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ScimStorageProviderFactoryValidationTest {

    private static final String CUSTOM = "urn:example:custom:2.0:User";

    private ComponentModel modelWith(List<String> mappings) {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle(ScimSettings.AUTH_METHOD, "none");
        config.putSingle(ScimSettings.ENDPOINT, "https://scim.example.com/scim/v2");
        config.put(ScimSettings.USERS_EXTENSION_ATTRIBUTES, mappings);
        model.setConfig(config);
        model.setId("comp");
        return model;
    }

    /** The saved component, or null for a create. */
    private ComponentModel stored;
    /** Whether the save is the startup move. */
    private boolean startupMove;
    /** The realm roles that exist. */
    private final List<String> roles = new ArrayList<>();

    private void validate(ComponentModel model, GroupModel... groups) {
        var session = mock(KeycloakSession.class);
        var realm = mock(RealmModel.class);
        var groupProvider = mock(GroupProvider.class);
        when(session.groups()).thenReturn(groupProvider);
        when(groupProvider.getGroupsStream(realm)).thenAnswer(invocation -> Stream.of(groups));
        when(realm.getComponentsStream()).thenReturn(Stream.empty());
        if (stored != null) {
            // Keycloak gives a detached copy.
            when(realm.getComponent(stored.getId())).thenAnswer(invocation -> copyOf(stored));
        }
        if (startupMove) {
            when(session.getAttribute(ScimStorageProviderFactory.KEY_MOVE_ATTRIBUTE)).thenReturn(Boolean.TRUE);
        }
        roles.forEach(name -> when(realm.getRole(name)).thenReturn(mock(RoleModel.class)));
        new ScimStorageProviderFactory().validateConfiguration(session, realm, model);
    }

    private static ComponentModel copyOf(ComponentModel model) {
        var copy = new ComponentModel(model);
        copy.setConfig(new MultivaluedHashMap<>(model.getConfig()));
        return copy;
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

    // --- users-bulk-batch-size ---

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "x", "21"})
    void usersBulkBatchSize_outsideOneToDrainSize_isRejected(String value) {
        NodeSettings.install(NodeSettings.read(k -> null, k -> null));
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.USERS_BULK_BATCH_SIZE, value);

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(ScimSettings.USERS_BULK_BATCH_SIZE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "10", "20"})
    void usersBulkBatchSize_withinDrainSize_passes(String value) {
        NodeSettings.install(NodeSettings.read(k -> null, k -> null));
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.USERS_BULK_BATCH_SIZE, value);

        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
    }

    @Test
    void usersBulkBatchSize_blank_isRemoved() {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.USERS_BULK_BATCH_SIZE, " ");

        validate(model);

        assertThat(model.getConfig()).doesNotContainKey(ScimSettings.USERS_BULK_BATCH_SIZE);
    }

    @Test
    void usersBulkBatchSize_unchangedOldValue_doesNotBlockASave() {
        NodeSettings.install(NodeSettings.read(k -> null, k -> null));
        stored = modelWith(List.of());
        stored.getConfig().putSingle(ScimSettings.USERS_BULK_BATCH_SIZE, "500");
        var model = copyOf(stored);
        model.getConfig().putSingle(ScimSettings.USERS_USERNAME_SOURCE, "email");

        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
    }

    // --- admin-on-failure + users-bulk-create incompatibility ---

    private ComponentModel modelWithAdminOnFailureAndBulk(String adminOnFailure, boolean bulkCreate) {
        var model = modelWith(List.of());
        if (adminOnFailure != null) {
            model.getConfig().putSingle(ScimSettings.ADMIN_ON_FAILURE, adminOnFailure);
        }
        model.getConfig().putSingle(ScimSettings.USERS_BULK_CREATE, String.valueOf(bulkCreate));
        return model;
    }

    @ParameterizedTest
    @ValueSource(strings = {"undo-change", "undo-if-temporary"})
    void anUndo_withBulkCreate_isRejected(String adminOnFailure) {
        assertThatThrownBy(() -> validate(modelWithAdminOnFailureAndBulk(adminOnFailure, true)))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("admin-on-failure=" + adminOnFailure)
            .hasMessageContaining("users-bulk-create");
    }

    @Test
    void keepChange_withBulkCreate_passes() {
        assertThatCode(() -> validate(modelWithAdminOnFailureAndBulk("keep-change", true)))
            .doesNotThrowAnyException();
    }

    @Test
    void anUndo_withoutBulkCreate_passes() {
        assertThatCode(() -> validate(modelWithAdminOnFailureAndBulk("undo-change", false)))
            .doesNotThrowAnyException();
    }

    // --- groups-coalesce-seconds + groups-patch-batch-size ---

    private ComponentModel modelWithCoalesce(String adminOnFailure, String seconds) {
        var model = modelWith(List.of());
        if (adminOnFailure != null) {
            model.getConfig().putSingle(ScimSettings.ADMIN_ON_FAILURE, adminOnFailure);
        }
        model.getConfig().putSingle(ScimSettings.GROUPS_COALESCE_SECONDS, seconds);
        return model;
    }

    @ParameterizedTest
    @ValueSource(strings = {"undo-change", "undo-if-temporary"})
    void anUndo_withCoalescing_isRejected(String adminOnFailure) {
        assertThatThrownBy(() -> validate(modelWithCoalesce(adminOnFailure, "1")))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("admin-on-failure=" + adminOnFailure)
            .hasMessageContaining("groups-coalesce-seconds");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "1", "60"})
    void aCoalesceWaitFromZeroToSixty_passes(String seconds) {
        assertThatCode(() -> validate(modelWithCoalesce(null, seconds))).doesNotThrowAnyException();
    }

    @Test
    void anUndo_withoutCoalescing_passes() {
        assertThatCode(() -> validate(modelWithCoalesce("undo-change", "0"))).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1", "61", "1.5", "", " 1", "abc"})
    void aCoalesceWaitOutsideZeroToSixty_isRejected(String seconds) {
        assertThatThrownBy(() -> validate(modelWithCoalesce(null, seconds)))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("groups-coalesce-seconds must be a whole number from 0 to 60");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-5", "x"})
    void aGroupsPatchBatchSizeBelowOne_isRejected(String size) {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.GROUPS_PATCH_BATCH_SIZE, size);
        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("groups-patch-batch-size");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "101", "-1", "x", "10.5"})
    void aMaxRemovalPercentOutsideOneToOneHundred_isRejected(String percent) {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.LDAP_RECONCILER_MAX_REMOVAL_PERCENT, percent);
        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("ldap-reconciler-max-removal-percent");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "10", "100"})
    void aMaxRemovalPercentFromOneToOneHundred_passes(String percent) {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.LDAP_RECONCILER_MAX_REMOVAL_PERCENT, percent);
        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "299", "-300", "x", "600.5"})
    void aDriftIntervalBelowTheFloor_isRejected(String seconds) {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.DRIFT_CHECK_INTERVAL_SECONDS, seconds);
        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("drift-check-interval-seconds");
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "300", "86400"})
    void aDriftIntervalOfZeroOrAtLeastTheFloor_passes(String seconds) {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.DRIFT_CHECK_INTERVAL_SECONDS, seconds);
        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
    }

    /** Old keys are moved first, then checked under their new names. */
    @Test
    void oldRollbackAndBulkKeys_areMovedThenRejected() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle(ScimSettings.ENDPOINT, "https://scim.example.com/scim/v2");
        config.putSingle("rollback-strategy", "always");
        config.putSingle("bulk-enabled", "true");
        model.setConfig(config);
        model.setId("comp");

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("admin-on-failure=undo-change")
            .hasMessageContaining("users-bulk-create");
    }

    // --- sync-export-page-size + sync-export-page-max-seconds ---

    private ComponentModel modelWithPaging(String pageSize, String pageMaxSeconds) {
        var model = modelWith(List.of());
        if (pageSize != null) {
            model.getConfig().putSingle("sync-export-page-size", pageSize);
        }
        if (pageMaxSeconds != null) {
            model.getConfig().putSingle("sync-export-page-max-seconds", pageMaxSeconds);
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

        assertThat(model.getConfig().getFirst("sync-export-page-size")).isEqualTo("50");
        assertThat(model.getConfig().getFirst("sync-export-page-max-seconds")).isEqualTo("45");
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
            .hasMessageContaining("sync-export-page-size");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "0", "-1", "abc", " 5", "2.5", "1_000", "50\n", "99999999999999999999"})
    void pageMaxSeconds_notAPositiveWholeNumber_isRejected(String value) {
        assertThatThrownBy(() -> validate(modelWithPaging(null, value)))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("sync-export-page-max-seconds");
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

    private ComponentModel modelWithExportPageSize(String value) {
        var model = modelWith(List.of());
        if (value != null) {
            model.getConfig().putSingle(ScimSettings.SYNC_EXPORT_PAGE_SIZE, value);
        }
        return model;
    }

    @Test
    void anUnsetPageSettingReadsAsItsDefault() {
        var model = modelWithExportPageSize(null);

        assertThat(ScimSettings.of(model).syncExportPageSize()).isEqualTo(50);
    }

    @Test
    void aStoredPageSettingIsRead() {
        var model = modelWithExportPageSize("200");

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
        var model = modelWithExportPageSize(value);

        assertThat(ScimSettings.of(model).syncExportPageSize()).isEqualTo(50);
    }

    @Test
    void aPageSettingWithALeadingPlusIsRead() {
        var model = modelWithExportPageSize("+5");

        assertThat(ScimSettings.of(model).syncExportPageSize()).isEqualTo(5);
    }

    // --- users-removal ---

    private ComponentModel modelWithDeleteMode(String deleteMode) {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.USERS_REMOVAL, deleteMode);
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
            .hasMessageContaining("users-removal");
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

    // --- groups-name-regex validation ---

    private GroupModel groupNamed(String name) {
        var group = mock(GroupModel.class);
        when(group.getName()).thenReturn(name);
        return group;
    }

    private ComponentModel modelWithGroupFilter(String pattern) {
        var model = modelWith(List.of());
        if (pattern != null) {
            model.getConfig().putSingle(ScimSettings.GROUPS_NAME_REGEX, pattern);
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
            .hasMessageContaining(ScimSettings.GROUPS_NAME_REGEX)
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
            .hasMessageContaining(ScimSettings.GROUPS_NAME_REGEX);
    }

    @Test
    void groupFilterInvalidRegex_messageContainsPatternSyntaxDetail() {
        assertThatThrownBy(() -> validate(modelWithGroupFilter("(*invalid)")))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining("valid Java regular expression");
    }

    // --- groups-under validation ---

    private ComponentModel modelWithSubgroupOf(String name) {
        var model = modelWith(List.of());
        if (name != null) {
            model.getConfig().putSingle(ScimSettings.GROUPS_UNDER, name);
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
            .hasMessageContaining(ScimSettings.GROUPS_UNDER)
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
            .hasMessageContaining(ScimSettings.GROUPS_UNDER);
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
            .hasMessageContaining(ScimSettings.GROUPS_UNDER);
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
            .hasMessageContaining(ScimSettings.GROUPS_UNDER)
            .hasMessageContaining("Create or import a matching group first");
    }

    @Test
    void bothGroupFiltersMatching_passes() {
        var model = modelWithSubgroupOf("departments");
        model.getConfig().putSingle(ScimSettings.GROUPS_NAME_REGEX, "engineering.*");

        assertThatCode(() -> validate(model, groupNamed("departments"), groupNamed("engineering")))
            .doesNotThrowAnyException();
    }

    @Test
    void matchingGroupFilterDoesNotBypassMissingSubgroupOf() {
        var model = modelWithSubgroupOf("departments");
        model.getConfig().putSingle(ScimSettings.GROUPS_NAME_REGEX, "engineering.*");

        assertThatThrownBy(() -> validate(model, groupNamed("engineering")))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(ScimSettings.GROUPS_UNDER);
    }

    @Test
    void groupFilterPropertyIsRegistered() {
        var property = new ScimStorageProviderFactory().getConfigProperties().stream()
            .filter(p -> ScimSettings.GROUPS_NAME_REGEX.equals(p.getName()))
            .findFirst();
        assertThat(property).isPresent();
        assertThat(property.get().getType()).isEqualTo(org.keycloak.provider.ProviderConfigProperty.STRING_TYPE);
    }

    // --- moving old keys ---

    /** A config as an old release saved it: old keys only. */
    private ComponentModel oldKeysModel() {
        var model = new ComponentModel();
        var config = new MultivaluedHashMap<String, String>();
        config.putSingle(ScimSettings.ENDPOINT, "https://scim.example.com/scim/v2");
        config.putSingle("auth-mode", "NONE");
        config.putSingle("group-patchOp", "false");
        config.putSingle("sync-page-size", "50");
        model.setConfig(config);
        model.setId("comp");
        return model;
    }

    @Test
    void oldKeysOnCreate_areMovedToNewKeys() {
        var model = oldKeysModel();

        validate(model);

        assertThat(model.getConfig().getFirst(ScimSettings.GROUPS_UPDATE_METHOD)).isEqualTo("put");
        assertThat(model.getConfig().getFirst(ScimSettings.AUTH_METHOD)).isEqualTo("none");
        assertThat(model.getConfig().getFirst(ScimSettings.SYNC_EXPORT_PAGE_SIZE)).isEqualTo("50");
    }

    @Test
    void startupMove_movesKeysAndSkipsTheChecks() {
        var model = oldKeysModel();
        model.getConfig().putSingle("group-filter", "nothing-matches");
        stored = copyOf(model);
        startupMove = true;

        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
        assertThat(model.getConfig().getFirst(ScimSettings.GROUPS_NAME_REGEX)).isEqualTo("nothing-matches");
    }

    @Test
    void anOrdinarySave_stillRunsAnExistingCheckOnAnUnchangedValue() {
        var model = oldKeysModel();
        model.getConfig().putSingle("group-filter", "nothing-matches");
        stored = copyOf(model);

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(ScimSettings.GROUPS_NAME_REGEX)
            .hasMessageContaining("does not match any existing group in this realm");
    }

    /** The moved copy of the stored config makes the old role count as unchanged. */
    @Test
    void anUnmovedComponent_withAMissingRole_canSaveAnotherField() {
        var old = oldKeysModel();
        old.getConfig().putSingle("propagation-role", "gone");
        stored = old;
        var model = copyOf(old);
        model.getConfig().putSingle(ScimSettings.SYNC_EXPORT_PAGE_SIZE, "100");

        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
        assertThat(model.getConfig().getFirst("sync-page-size")).isEqualTo("100");
    }

    // --- users-required-role ---

    @Test
    void aMissingRequiredRole_whenChanged_isRejected() {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.USERS_REQUIRED_ROLE, "gone");

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(ScimSettings.USERS_REQUIRED_ROLE);
    }

    @Test
    void aMissingRequiredRole_whenUnchanged_passes() {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.USERS_REQUIRED_ROLE, "gone");
        stored = copyOf(model);

        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
    }

    @Test
    void anExistingRequiredRole_passes() {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.USERS_REQUIRED_ROLE, "scim-user");
        roles.add("scim-user");

        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
    }

    // --- endpoint ---

    @ParameterizedTest
    @ValueSource(strings = {"ftp://x", "", "/scim/v2", "https://", "not a url"})
    void anEndpointThatIsNotAnHttpUrl_whenChanged_isRejected(String endpoint) {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.ENDPOINT, endpoint);

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(ScimSettings.ENDPOINT);
    }

    @Test
    void aMissingEndpoint_onCreate_isRejected() {
        var model = modelWith(List.of());
        model.getConfig().remove(ScimSettings.ENDPOINT);

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(ScimSettings.ENDPOINT);
    }

    @Test
    void aBadEndpoint_whenUnchanged_passes() {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.ENDPOINT, "ftp://x");
        stored = copyOf(model);

        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
    }

    // --- auth-method fields ---

    @Test
    void basicWithoutPassword_isRejected() {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.AUTH_METHOD, "basic");
        model.getConfig().putSingle(ScimSettings.AUTH_BASIC_USERNAME, "u");

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(ScimSettings.AUTH_BASIC_PASSWORD);
    }

    @Test
    void basicWithUsernameAndPassword_passes() {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.AUTH_METHOD, "basic");
        model.getConfig().putSingle(ScimSettings.AUTH_BASIC_USERNAME, "u");
        model.getConfig().putSingle(ScimSettings.AUTH_BASIC_PASSWORD, "p");

        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
    }

    /** The save does not read the vault: a reference is stored as it is. */
    @Test
    void aVaultReferenceAsTheBearerToken_passes() {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.AUTH_METHOD, "bearer");
        model.getConfig().putSingle(ScimSettings.AUTH_BEARER_TOKEN, "${vault.not-there}");

        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
    }

    /** The old secret does not move from basic to bearer, so the switch needs a token. */
    @Test
    void aSwitchFromBasicToBearer_withoutAToken_isRejected() {
        var old = modelWith(List.of());
        old.getConfig().putSingle(ScimSettings.AUTH_METHOD, "basic");
        old.getConfig().putSingle(ScimSettings.AUTH_BASIC_USERNAME, "u");
        old.getConfig().putSingle(ScimSettings.AUTH_BASIC_PASSWORD, "p");
        stored = old;
        var model = copyOf(old);
        model.getConfig().putSingle(ScimSettings.AUTH_METHOD, "bearer");

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(ScimSettings.AUTH_BEARER_TOKEN);
    }

    @ParameterizedTest
    @ValueSource(strings = {ScimSettings.AUTH_BASIC_PASSWORD, ScimSettings.AUTH_BEARER_TOKEN,
        ScimSettings.AUTH_OAUTH_CLIENT_SECRET})
    void theMaskValueAsASecret_onCreate_isRejected(String key) {
        var model = modelWith(List.of());
        model.getConfig().putSingle(key, "**********");

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(key);
    }

    @Test
    void oauthWithoutClientId_isRejected() {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.AUTH_METHOD, "oauth-client-credentials");
        model.getConfig().putSingle(ScimSettings.AUTH_OAUTH_TOKEN_URL, "https://idp.example.com/token");
        model.getConfig().putSingle(ScimSettings.AUTH_OAUTH_CLIENT_SECRET, "s");

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(ScimSettings.AUTH_OAUTH_CLIENT_ID);
    }

    @Test
    void oauthWithAnFtpTokenUrl_isRejected() {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.AUTH_METHOD, "oauth-client-credentials");
        model.getConfig().putSingle(ScimSettings.AUTH_OAUTH_TOKEN_URL, "ftp://idp.example.com/token");
        model.getConfig().putSingle(ScimSettings.AUTH_OAUTH_CLIENT_ID, "c");
        model.getConfig().putSingle(ScimSettings.AUTH_OAUTH_CLIENT_SECRET, "s");

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(ScimSettings.AUTH_OAUTH_TOKEN_URL);
    }

    // --- sync-export-page-max-seconds limit ---

    @Test
    void aPageTimeLimitOf300_whenChanged_isRejected() {
        var model = modelWithPaging(null, "300");

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(ScimSettings.SYNC_EXPORT_PAGE_MAX_SECONDS);
    }

    @Test
    void aPageTimeLimitOf300_whenUnchanged_passes() {
        var model = modelWithPaging(null, "300");
        stored = copyOf(model);

        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
    }

    // --- list options ---

    @ParameterizedTest
    @ValueSource(strings = {ScimSettings.AUTH_METHOD, ScimSettings.USERS_USERNAME_SOURCE,
        ScimSettings.USERS_UPDATE_METHOD, ScimSettings.GROUPS_UPDATE_METHOD, ScimSettings.ADMIN_ON_FAILURE,
        ScimSettings.SYNC_IMPORT_MODE, ScimSettings.SYNC_ON_FAILURE, ScimSettings.CONTENT_TYPE})
    void anUnknownListValue_whenChanged_isRejected(String key) {
        var model = modelWith(List.of());
        model.getConfig().putSingle(key, "bogus");

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(key)
            .hasMessageContaining("bogus");
    }

    @Test
    void anUnknownListValue_whenUnchanged_passes() {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.SYNC_ON_FAILURE, "bogus");
        stored = copyOf(model);

        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
    }

    /** A mapped list value is moved to lower case, so another case is accepted. */
    @Test
    void aMappedListValue_inAnotherCase_isAccepted() {
        var model = modelWith(List.of());
        model.getConfig().putSingle(ScimSettings.AUTH_METHOD, "BASIC");
        model.getConfig().putSingle(ScimSettings.AUTH_BASIC_USERNAME, "u");
        model.getConfig().putSingle(ScimSettings.AUTH_BASIC_PASSWORD, "p");
        model.getConfig().putSingle(ScimSettings.GROUPS_UPDATE_METHOD, "PUT");

        assertThatCode(() -> validate(model)).doesNotThrowAnyException();
        assertThat(model.getConfig().getFirst(ScimSettings.AUTH_METHOD)).isEqualTo("basic");
        assertThat(model.getConfig().getFirst(ScimSettings.GROUPS_UPDATE_METHOD)).isEqualTo("put");
    }

    /** These values are not moved to lower case, and the runtime matches them exactly. */
    @ParameterizedTest
    @CsvSource({"sync-on-failure, STOP", "users-username-source, EMAIL", "content-type, Application/JSON"})
    void anUnmappedListValue_inAnotherCase_whenChanged_isRejected(String key, String value) {
        var model = modelWith(List.of());
        model.getConfig().putSingle(key, value);

        assertThatThrownBy(() -> validate(model))
            .isInstanceOf(ComponentValidationException.class)
            .hasMessageContaining(key)
            .hasMessageContaining(value);
    }
}
