
package edu.course.lab.cms.content;

import edu.course.lab.cms.app.PersistenceConfig;
import edu.course.lab.cms.content.model.ArticleStatus;
import edu.course.lab.cms.content.model.ReviewResult;
import edu.course.lab.cms.content.model.VisibilityScope;
import edu.course.lab.cms.content.service.ArticleCommandGateway;
import edu.course.lab.cms.content.service.ArticleCommandService;
import edu.course.lab.cms.content.service.ArticleQueryService;
import edu.course.lab.cms.content.web.ArticleDraftRequest;
import edu.course.lab.cms.content.web.ArticleSearchQuery;
import edu.course.lab.cms.content.web.PublishBatchRequest;
import edu.course.lab.cms.content.web.ReviewRequest;
import edu.course.lab.cms.platform.api.ApiException;
import edu.course.lab.cms.platform.audit.AuditConstants;
import edu.course.lab.cms.platform.session.CurrentUser;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "CMS_VERIFY_MYSQL", matches = "true")
class ArticleMySqlTest {
    private static final CurrentUser AUTHOR = new CurrentUser(9102L, 1L,
            Set.of(ContentPermissions.ARTICLE_CREATE, ContentPermissions.ARTICLE_SUBMIT,
                    ContentPermissions.ARTICLE_PUBLISH));
    private static final CurrentUser REVIEWER = new CurrentUser(9103L, 1L,
            Set.of(ContentPermissions.ARTICLE_REVIEW));
    private static final CurrentUser MECH_READER = new CurrentUser(9104L, 1L, Set.of());
    private static final CurrentUser OTHER_READER = new CurrentUser(9105L, 2L, Set.of());
    private static final String TAG_PREFIX = "C验收-";

    @Test
    void workflowVisibilityBatchAndAuditRunAgainstRealMySql() {
        try (var context = new AnnotationConfigApplicationContext(PersistenceConfig.class)) {
            var commands = context.getBean(ArticleCommandService.class);
            var gateway = context.getBean(ArticleCommandGateway.class);
            var queries = context.getBean(ArticleQueryService.class);
            var jdbc = new JdbcTemplate(context.getBean(DataSource.class));
            String tag = TAG_PREFIX + System.nanoTime();
            boolean createdHelpers = ensureMinimalReferenceData(jdbc);
            try {
                final long firstId = commands.create(AUTHOR, draft(tag + "-机电通报", VisibilityScope.LAB_TYPE, 1L)).id();
                commands.submit(AUTHOR, firstId);
                gateway.review(REVIEWER, firstId, review(ReviewResult.RETURNED, "补充用电检查条款"));
                var revision = draft(tag + "-机电通报修订", VisibilityScope.LAB_TYPE, 1L);
                revision.setBody("已补充每日用电检查。");
                commands.update(AUTHOR, firstId, revision);
                commands.submit(AUTHOR, firstId);
                gateway.review(REVIEWER, firstId, review(ReviewResult.APPROVED, "同意发布"));
                gateway.publish(AUTHOR, firstId);

                ArticleSearchQuery keyword = new ArticleSearchQuery();
                keyword.setKeyword("机电通报修订");
                assertEquals(1, queries.listVisible(MECH_READER, keyword).total());
                assertEquals(0, queries.listVisible(OTHER_READER, keyword).total());
                var hidden = assertThrows(ApiException.class, () -> queries.getVisible(OTHER_READER, firstId));
                assertEquals(404, hidden.status().value());

                var secondReview = assertThrows(ApiException.class,
                        () -> gateway.review(REVIEWER, firstId, review(ReviewResult.APPROVED, null)));
                assertEquals(409, secondReview.status().value());

                final long secondId = approved(commands, gateway, tag + "-批量成功");
                final long rollbackProbe = commands.create(AUTHOR, draft(tag + "-批量失败", VisibilityScope.ALL, null)).id();
                commands.submit(AUTHOR, rollbackProbe);
                PublishBatchRequest batch = new PublishBatchRequest();
                batch.setArticleIds(List.of(secondId, rollbackProbe));
                var batchFailed = assertThrows(ApiException.class, () -> gateway.publishBatch(AUTHOR, batch));
                assertEquals(409, batchFailed.status().value());
                assertEquals("APPROVED", statusOf(jdbc, secondId));
                assertEquals("IN_REVIEW", statusOf(jdbc, rollbackProbe));
                assertEquals(0, countAudit(jdbc, AuditConstants.ACTION_PUBLISH, secondId, "SUCCESS"));
                assertEquals(0, countAudit(jdbc, AuditConstants.ACTION_PUBLISH, secondId, "FAILURE"));
                assertEquals(1, countAudit(jdbc, AuditConstants.ACTION_PUBLISH, rollbackProbe, "FAILURE"));

                gateway.publish(AUTHOR, secondId);
                gateway.offline(AUTHOR, firstId);
                ArticleSearchQuery all = new ArticleSearchQuery();
                assertTrue(queries.listVisible(MECH_READER, all).items().stream()
                        .noneMatch(item -> item.id() == firstId));
                ArticleSearchQuery search = new ArticleSearchQuery();
                search.setKeyword("机电通报修订");
                assertEquals(0, queries.listVisible(MECH_READER, search).total());
                assertEquals(404, assertThrows(ApiException.class,
                        () -> queries.getVisible(MECH_READER, firstId)).status().value());

                var publishedDelete = assertThrows(ApiException.class, () -> commands.delete(AUTHOR, secondId));
                assertEquals(409, publishedDelete.status().value());
                gateway.offline(AUTHOR, secondId);
                commands.delete(AUTHOR, secondId);
                assertEquals(1, deletedFlag(jdbc, secondId));

                // 成功审计随业务回滚：发布后在同一事务中主动失败，SUCCESS 记录不得留下
                long auditTarget = approved(commands, gateway, tag + "-审计回滚");
                var tx = new org.springframework.transaction.support.TransactionTemplate(
                        context.getBean(org.springframework.transaction.PlatformTransactionManager.class));
                assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
                    commands.publish(AUTHOR, auditTarget);
                    throw new IllegalStateException("模拟业务失败");
                }));
                assertEquals("APPROVED", statusOf(jdbc, auditTarget));
                assertEquals(0, countAudit(jdbc, AuditConstants.ACTION_PUBLISH, auditTarget, "SUCCESS"));
                commands.delete(AUTHOR, auditTarget);
            } finally {
                jdbc.update("DELETE FROM cms_review_record WHERE article_id IN (SELECT id FROM cms_article WHERE title LIKE ?)",
                        tag + "%");
                jdbc.update("DELETE FROM cms_operation_log WHERE target_type = ? AND target_id IN (SELECT id FROM cms_article WHERE title LIKE ?)",
                        AuditConstants.TARGET_ARTICLE, tag + "%");
                jdbc.update("DELETE FROM cms_article WHERE title LIKE ?", tag + "%");
                if (createdHelpers) {
                    jdbc.update("DELETE FROM cms_category WHERE id IN (3, 106)");
                    jdbc.update("DELETE FROM lab_type WHERE id IN (1, 2)");
                }
            }
        }
    }

    private static long approved(ArticleCommandService commands, ArticleCommandGateway gateway, String title) {
        long id = commands.create(AUTHOR, draft(title, VisibilityScope.ALL, null)).id();
        commands.submit(AUTHOR, id);
        gateway.review(REVIEWER, id, review(ReviewResult.APPROVED, "通过"));
        return id;
    }

    private static ArticleDraftRequest draft(String title, VisibilityScope visibility, Long labTypeId) {
        var request = new ArticleDraftRequest();
        request.setTitle(title);
        request.setBody("虚构的验收正文");
        request.setCategoryId(106L);
        request.setVisibility(visibility);
        request.setTargetLabTypeId(labTypeId);
        return request;
    }

    private static ReviewRequest review(ReviewResult result, String reason) {
        var request = new ReviewRequest();
        request.setResult(result);
        request.setReason(reason);
        return request;
    }

    private static String statusOf(JdbcTemplate jdbc, long articleId) {
        return jdbc.queryForObject("SELECT status FROM cms_article WHERE id = ?", String.class, articleId);
    }

    private static int deletedFlag(JdbcTemplate jdbc, long articleId) {
        Integer deleted = jdbc.queryForObject("SELECT deleted FROM cms_article WHERE id = ?", Integer.class, articleId);
        return deleted == null ? 0 : deleted;
    }

    private static long countAudit(JdbcTemplate jdbc, String action, long articleId, String result) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM cms_operation_log
                WHERE target_type = ? AND action = ? AND target_id = ? AND result = ?
                """, Long.class, AuditConstants.TARGET_ARTICLE, action, articleId, result);
        return count == null ? 0 : count;
    }

    private static boolean ensureMinimalReferenceData(JdbcTemplate jdbc) {
        boolean created = false;
        if (!tableExists(jdbc, "lab_type")) {
            jdbc.execute("""
                    CREATE TABLE lab_type (
                        id BIGINT NOT NULL,
                        code VARCHAR(32) NOT NULL,
                        name VARCHAR(64) NOT NULL,
                        PRIMARY KEY (id)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);
            created = true;
        }
        if (!tableExists(jdbc, "cms_category")) {
            jdbc.execute("""
                    CREATE TABLE cms_category (
                        id BIGINT NOT NULL,
                        parent_id BIGINT NOT NULL DEFAULT 0,
                        name VARCHAR(64) NOT NULL,
                        sort_order INT NOT NULL DEFAULT 0,
                        enabled TINYINT(1) NOT NULL DEFAULT 1,
                        PRIMARY KEY (id)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);
            created = true;
        }
        jdbc.update("INSERT IGNORE INTO lab_type (id, code, name) VALUES (1, 'ELECTROMECHANICAL', '机电类'), (2, 'OTHER', '其他类')");
        jdbc.update("INSERT IGNORE INTO cms_category (id, parent_id, name, sort_order, enabled) VALUES (3, 0, '安全通报', 30, 1), (106, 3, '机电类通报', 20, 1)");
        if (!tableExists(jdbc, "cms_article")) {
            throw new IllegalStateException("请先执行 db/init/003-content.sql");
        }
        return created;
    }

    private static boolean tableExists(JdbcTemplate jdbc, String tableName) {
        Long count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name = ?
                """, Long.class, tableName);
        return count != null && count > 0;
    }
}
