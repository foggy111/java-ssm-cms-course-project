
package edu.course.lab.cms.content;

import edu.course.lab.cms.content.mapper.ArticleMapper;
import edu.course.lab.cms.content.model.Article;
import edu.course.lab.cms.content.model.ArticleStatus;
import edu.course.lab.cms.content.model.ReviewRecord;
import edu.course.lab.cms.content.model.ReviewResult;
import edu.course.lab.cms.content.model.VisibilityScope;
import edu.course.lab.cms.content.service.ArticleCommandGateway;
import edu.course.lab.cms.content.service.ArticleCommandService;
import edu.course.lab.cms.content.spi.CategoryView;
import edu.course.lab.cms.content.web.ArticleDraftRequest;
import edu.course.lab.cms.content.web.PublishBatchRequest;
import edu.course.lab.cms.content.web.ReviewRequest;
import edu.course.lab.cms.platform.api.ApiException;
import edu.course.lab.cms.platform.audit.AuditConstants;
import edu.course.lab.cms.platform.session.CurrentUser;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArticleWorkflowTest {
    private final LinkedHashMap<Long, Article> articles = new LinkedHashMap<>();
    private final List<ReviewRecord> reviews = new ArrayList<>();
    private InMemoryContentSupport.RecordingAudit audit;
    private InMemoryContentSupport.MemoryCatalog catalog;
    private ArticleCommandService commands;
    private ArticleCommandGateway gateway;
    private final CurrentUser author = user(2, 1, ContentPermissions.ARTICLE_CREATE,
            ContentPermissions.ARTICLE_SUBMIT, ContentPermissions.ARTICLE_PUBLISH);
    private final CurrentUser reviewer = user(3, 1, ContentPermissions.ARTICLE_REVIEW);
    private final CurrentUser otherAuthor = user(9, 1, ContentPermissions.ARTICLE_CREATE,
            ContentPermissions.ARTICLE_SUBMIT);

    @BeforeEach
    void setUp() {
        audit = InMemoryContentSupport.audit();
        catalog = InMemoryContentSupport.catalog(
                new CategoryView(3, 0, "安全通报", 30, true),
                new CategoryView(106, 3, "机电类通报", 20, true),
                new CategoryView(107, 3, "停用通报", 30, false));
        commands = new ArticleCommandService(
                InMemoryContentSupport.articles(articles),
                InMemoryContentSupport.reviews(reviews),
                catalog,
                catalog,
                audit);
        gateway = new ArticleCommandGateway(commands, audit);
    }

    @Test
    void returnedArticleCanBeEditedAndResubmitted() {
        long id = commands.create(author, draft("机床防护通报", VisibilityScope.LAB_TYPE, 1L)).id();
        commands.submit(author, id);
        gateway.review(reviewer, id, review(ReviewResult.RETURNED, "补充用电检查条款"));
        assertEquals(ArticleStatus.RETURNED, articles.get(id).getStatus());
        assertEquals(1, reviews.size());

        ArticleDraftRequest revision = draft("机床防护通报（修订）", VisibilityScope.LAB_TYPE, 1L);
        revision.setBody("已补充每班开机前的用电检查要求。");
        assertEquals("机床防护通报（修订）", commands.update(author, id, revision).title());
        assertEquals(ArticleStatus.IN_REVIEW, commands.submit(author, id).status());
        assertEquals(ArticleStatus.APPROVED, gateway.review(reviewer, id, review(ReviewResult.APPROVED, null)).status());
        assertEquals(2, reviews.size());
        assertTrue(audit.events.contains("SUCCESS:" + AuditConstants.ACTION_RETURN + ":" + id));
        assertTrue(audit.events.contains("SUCCESS:" + AuditConstants.ACTION_APPROVE + ":" + id));
    }

    @Test
    void duplicateReviewIsRejectedWithConflict() {
        long id = submitDraft();
        gateway.review(reviewer, id, review(ReviewResult.APPROVED, null));
        var duplicate = assertThrows(ApiException.class,
                () -> gateway.review(reviewer, id, review(ReviewResult.APPROVED, null)));
        assertEquals(409, duplicate.status().value());
        assertEquals("ARTICLE_STATUS_CONFLICT", duplicate.code());
        assertEquals(1, reviews.size());
        assertTrue(audit.events.contains("FAILURE:" + AuditConstants.ACTION_APPROVE + ":" + id));
    }

    @Test
    void onlyAuthorCanEditOwnDraftOrReturnedArticle() {
        long id = commands.create(author, draft("草稿", VisibilityScope.ALL, null)).id();
        var hidden = assertThrows(ApiException.class,
                () -> commands.update(otherAuthor, id, draft("抢改", VisibilityScope.ALL, null)));
        assertEquals(404, hidden.status().value());

        commands.submit(author, id);
        var locked = assertThrows(ApiException.class,
                () -> commands.update(author, id, draft("审核中不可改", VisibilityScope.ALL, null)));
        assertEquals(409, locked.status().value());
    }

    @Test
    void staleDeleteDoesNotRemoveArticlePublishedAfterRead() {
        long id = commands.create(author, draft("待删草稿", VisibilityScope.ALL, null)).id();
        bind(racingMapper(id, () -> articles.get(id).setStatus(ArticleStatus.PUBLISHED)));
        var conflict = assertThrows(ApiException.class, () -> commands.delete(author, id));
        assertEquals(409, conflict.status().value());
        assertEquals("ARTICLE_STATUS_CONFLICT", conflict.code());
        assertTrue(conflict.getMessage().contains("状态已变化"));
        assertEquals(ArticleStatus.PUBLISHED, articles.get(id).getStatus());
        assertEquals(0, articles.get(id).getDeleted());
    }

    @Test
    void softDeleteSqlMatchesAuthorAndOriginalStatus() throws Exception {
        try (var input = ArticleMapper.class.getResourceAsStream("/mapper/content/ArticleMapper.xml")) {
            String xml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            int update = xml.indexOf("id=\"casSoftDelete\"");
            assertTrue(update >= 0, "删除必须带原状态条件，不能直接 deleteById");
            String statement = xml.substring(update, xml.indexOf("</update>", update));
            assertTrue(statement.contains("SET deleted = 1"));
            assertTrue(statement.contains("AND author_id = #{authorId}"));
            assertTrue(statement.contains("AND status = #{expectedStatus}"));
            assertTrue(statement.contains("AND status != 'PUBLISHED'"));
            assertTrue(statement.contains("AND deleted = 0"));
        }
    }

    @Test
    void publishedArticleMustBeOfflinedBeforeDelete() {
        long id = approved();
        gateway.publish(author, id);
        var published = assertThrows(ApiException.class, () -> commands.delete(author, id));
        assertEquals(409, published.status().value());
        assertTrue(published.getMessage().contains("先下架"));

        gateway.offline(author, id);
        commands.delete(author, id);
        assertEquals(1, articles.get(id).getDeleted());
        assertTrue(audit.events.contains("SUCCESS:" + AuditConstants.ACTION_OFFLINE + ":" + id));
    }

    @Test
    void duplicateBatchIdsAreRejectedWithoutBlamingTheFirstArticle() {
        long ready = approved();
        PublishBatchRequest request = new PublishBatchRequest();
        request.setArticleIds(List.of(ready, ready));
        var failed = assertThrows(ApiException.class, () -> gateway.publishBatch(author, request));
        assertEquals(400, failed.status().value());
        assertEquals("DUPLICATE_ARTICLE_ID", failed.code());
        assertEquals(ArticleStatus.APPROVED, articles.get(ready).getStatus());
        assertTrue(audit.events.stream().noneMatch(
                event -> event.startsWith("FAILURE:" + AuditConstants.ACTION_PUBLISH)));
    }

    @Test
    void batchFailureAuditUsesTheArticleThatActuallyFailed() {
        long bad = submitDraft("未通过");
        long good = approved();
        PublishBatchRequest request = new PublishBatchRequest();
        request.setArticleIds(List.of(bad, good));
        var failed = assertThrows(ApiException.class, () -> gateway.publishBatch(author, request));
        assertEquals(409, failed.status().value());
        assertEquals(ArticleStatus.IN_REVIEW, articles.get(bad).getStatus());
        assertEquals(ArticleStatus.APPROVED, articles.get(good).getStatus());
        assertTrue(audit.events.contains("FAILURE:" + AuditConstants.ACTION_PUBLISH + ":" + bad));
        assertTrue(audit.events.stream().noneMatch(
                event -> event.equals("FAILURE:" + AuditConstants.ACTION_PUBLISH + ":" + good)));
    }

    @Test
    void batchPublishStopsWhenOneArticleIsNotReady() {
        long first = approved();
        long second = submitDraft("第二篇");
        PublishBatchRequest request = new PublishBatchRequest();
        request.setArticleIds(List.of(first, second));
        var failed = assertThrows(ApiException.class, () -> gateway.publishBatch(author, request));
        assertEquals(409, failed.status().value());
        assertEquals(ArticleStatus.APPROVED, articles.get(first).getStatus());
        assertEquals(ArticleStatus.IN_REVIEW, articles.get(second).getStatus());
        assertTrue(audit.events.contains("FAILURE:" + AuditConstants.ACTION_PUBLISH + ":" + second));
        assertTrue(audit.events.stream().noneMatch(
                event -> event.equals("FAILURE:" + AuditConstants.ACTION_PUBLISH + ":" + first)));
    }

    @Test
    void unpublishableCategoryCannotBePublished() {
        ArticleDraftRequest request = draft("停用分类", VisibilityScope.ALL, null);
        request.setCategoryId(107L);
        long id = commands.create(author, request).id();
        commands.submit(author, id);
        commands.review(reviewer, id, review(ReviewResult.APPROVED, null));
        var failed = assertThrows(ApiException.class, () -> gateway.publish(author, id));
        assertEquals("ARTICLE_STATUS_CONFLICT", failed.code());
        assertEquals(ArticleStatus.APPROVED, articles.get(id).getStatus());
    }

    @Test
    void staleUpdateDoesNotRevertStatusOrOverwriteANewerSubmission() {
        long id = commands.create(author, draft("原标题", VisibilityScope.ALL, null)).id();
        bind(racingMapper(id, () -> articles.get(id).setStatus(ArticleStatus.IN_REVIEW)));
        var conflict = assertThrows(ApiException.class,
                () -> commands.update(author, id, draft("并发改写", VisibilityScope.ALL, null)));
        assertEquals(409, conflict.status().value());
        assertEquals("ARTICLE_STATUS_CONFLICT", conflict.code());
        assertTrue(conflict.getMessage().contains("状态已变化"));
        assertEquals(ArticleStatus.IN_REVIEW, articles.get(id).getStatus());
        assertEquals("原标题", articles.get(id).getTitle());
    }

    @Test
    void switchingToPublicVisibilityClearsTargetLabType() {
        long id = commands.create(author, draft("定向通报", VisibilityScope.LAB_TYPE, 1L)).id();
        assertEquals(1L, articles.get(id).getTargetLabTypeId());
        bind(notNullUpdateMapper());
        commands.update(author, id, draft("改为全体可见", VisibilityScope.ALL, null));
        assertEquals(VisibilityScope.ALL, articles.get(id).getVisibility());
        assertEquals("改为全体可见", articles.get(id).getTitle());
        assertNull(articles.get(id).getTargetLabTypeId());
    }

    @Test
    void draftUpdateSqlWritesNullableTargetAndExpectedStatus() throws Exception {
        try (var input = ArticleMapper.class.getResourceAsStream("/mapper/content/ArticleMapper.xml")) {
            String xml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            int update = xml.indexOf("id=\"casUpdateDraft\"");
            assertTrue(update >= 0, "编辑必须用带原状态条件的 SQL，不能靠 updateById");
            String statement = xml.substring(update, xml.indexOf("</update>", update));
            assertTrue(statement.contains("target_lab_type_id = #{targetLabTypeId}"));
            assertTrue(statement.contains("AND status = #{expectedStatus}"));
            assertTrue(statement.contains("AND author_id = #{authorId}"));
            assertTrue(statement.contains("AND deleted = 0"));
        }
    }

    @Test
    void blankTitleBodyAndMissingVisibilityAreRejected() {
        var blankTitle = draft("   ", VisibilityScope.ALL, null);
        var titleError = assertThrows(ApiException.class, () -> commands.create(author, blankTitle));
        assertEquals(400, titleError.status().value());
        assertEquals("TITLE_REQUIRED", titleError.code());
        assertTrue(articles.isEmpty());

        var blankBody = draft("有效标题", VisibilityScope.ALL, null);
        blankBody.setBody(" \n\t ");
        var bodyError = assertThrows(ApiException.class, () -> commands.create(author, blankBody));
        assertEquals("BODY_REQUIRED", bodyError.code());

        var nullBody = draft("有效标题", VisibilityScope.ALL, null);
        nullBody.setBody(null);
        var nullBodyError = assertThrows(ApiException.class, () -> commands.create(author, nullBody));
        assertEquals("BODY_REQUIRED", nullBodyError.code());

        var missingVisibility = draft("有效标题", VisibilityScope.ALL, null);
        missingVisibility.setVisibility(null);
        var visibilityError = assertThrows(ApiException.class, () -> commands.create(author, missingVisibility));
        assertEquals("VISIBILITY_REQUIRED", visibilityError.code());
        assertTrue(articles.isEmpty());
    }

    @Test
    void blankTitleDoesNotChangeExistingDraft() {
        long id = commands.create(author, draft("原标题", VisibilityScope.ALL, null)).id();
        var error = assertThrows(ApiException.class,
                () -> commands.update(author, id, draft("  ", VisibilityScope.ALL, null)));
        assertEquals("TITLE_REQUIRED", error.code());
        assertEquals("原标题", articles.get(id).getTitle());
    }

    @Test
    void titleLongerThanColumnIsRejectedAndPaddingDoesNotCount() {
        var tooLong = draft("标".repeat(201), VisibilityScope.ALL, null);
        var error = assertThrows(ApiException.class, () -> commands.create(author, tooLong));
        assertEquals("TITLE_TOO_LONG", error.code());
        assertTrue(articles.isEmpty());

        String padded = " " + "标".repeat(200) + " ";
        assertEquals(200, commands.create(author, draft(padded, VisibilityScope.ALL, null)).title().length());
    }

    @Test
    void missingReviewResultIsNotTreatedAsReturn() {
        long id = submitDraft();
        var request = new ReviewRequest();
        var error = assertThrows(ApiException.class, () -> commands.review(reviewer, id, request));
        assertEquals(400, error.status().value());
        assertEquals("REVIEW_RESULT_REQUIRED", error.code());
        assertEquals(ArticleStatus.IN_REVIEW, articles.get(id).getStatus());
        assertEquals(0, reviews.size());
    }

    @Test
    void returnedReviewRequiresAReasonWithinColumnLength() {
        long id = submitDraft();
        var blank = assertThrows(ApiException.class,
                () -> commands.review(reviewer, id, review(ReviewResult.RETURNED, "   ")));
        assertEquals("REVIEW_REASON_REQUIRED", blank.code());
        assertEquals(ArticleStatus.IN_REVIEW, articles.get(id).getStatus());
        assertEquals(0, reviews.size());

        var tooLong = assertThrows(ApiException.class,
                () -> commands.review(reviewer, id, review(ReviewResult.RETURNED, "理".repeat(501))));
        assertEquals("REVIEW_REASON_TOO_LONG", tooLong.code());
        assertEquals(ArticleStatus.IN_REVIEW, articles.get(id).getStatus());
        assertEquals(0, reviews.size());
    }

    @Test
    void draftRejectsLabTypeMismatch() {
        var missing = assertThrows(ApiException.class,
                () -> commands.create(author, draft("缺类别", VisibilityScope.LAB_TYPE, null)));
        assertEquals("LAB_TYPE_REQUIRED", missing.code());

        var invalid = assertThrows(ApiException.class,
                () -> commands.create(author, draft("错类别", VisibilityScope.LAB_TYPE, 99L)));
        assertEquals("LAB_TYPE_INVALID", invalid.code());

        var forbidden = assertThrows(ApiException.class,
                () -> commands.create(author, draft("全体却带类别", VisibilityScope.ALL, 1L)));
        assertEquals("LAB_TYPE_NOT_ALLOWED", forbidden.code());
        assertTrue(articles.isEmpty());
    }

    private long submitDraft() {
        return submitDraft("机电设备安全通报");
    }

    private long submitDraft(String title) {
        long id = commands.create(author, draft(title, VisibilityScope.LAB_TYPE, 1L)).id();
        commands.submit(author, id);
        return id;
    }

    private long approved() {
        long id = submitDraft();
        commands.review(reviewer, id, review(ReviewResult.APPROVED, null));
        return id;
    }

    private static ArticleDraftRequest draft(String title, VisibilityScope visibility, Long labTypeId) {
        var request = new ArticleDraftRequest();
        request.setTitle(title);
        request.setBody("虚构的实验室安全通报正文。");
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

    private static CurrentUser user(long id, long labTypeId, String... permissions) {
        return new CurrentUser(id, labTypeId, Set.of(permissions));
    }

    private void bind(ArticleMapper mapper) {
        commands = new ArticleCommandService(
                mapper, InMemoryContentSupport.reviews(reviews), catalog, catalog, audit);
    }

    private ArticleMapper racingMapper(long articleId, Runnable afterFirstRead) {
        ArticleMapper delegate = InMemoryContentSupport.articles(articles);
        AtomicBoolean pending = new AtomicBoolean(true);
        return mapperProxy((proxy, method, args) -> {
            Object result = invokeMapper(delegate, method, args);
            if ("selectById".equals(method.getName())
                    && args != null
                    && args[0] instanceof Number number
                    && number.longValue() == articleId
                    && pending.compareAndSet(true, false)) {
                afterFirstRead.run();
            }
            return result;
        });
    }

    /**
     * 模拟 MyBatis-Plus 默认 updateStrategy=NOT_NULL：updateById 不写 null 字段。
     * 改成全体可见时目标类别会被设成 null，这种更新不会把列写成 NULL。
     */
    private ArticleMapper notNullUpdateMapper() {
        ArticleMapper delegate = InMemoryContentSupport.articles(articles);
        return mapperProxy((proxy, method, args) -> {
            if ("updateById".equals(method.getName())) {
                return mergeNonNull((Article) args[0]);
            }
            return invokeMapper(delegate, method, args);
        });
    }

    private int mergeNonNull(Article incoming) {
        Article existing = articles.get(incoming.getId());
        if (existing == null || (existing.getDeleted() != null && existing.getDeleted() != 0)) {
            return 0;
        }
        if (incoming.getTitle() != null) {
            existing.setTitle(incoming.getTitle());
        }
        if (incoming.getBody() != null) {
            existing.setBody(incoming.getBody());
        }
        if (incoming.getCategoryId() != null) {
            existing.setCategoryId(incoming.getCategoryId());
        }
        if (incoming.getVisibility() != null) {
            existing.setVisibility(incoming.getVisibility());
        }
        if (incoming.getTargetLabTypeId() != null) {
            existing.setTargetLabTypeId(incoming.getTargetLabTypeId());
        }
        if (incoming.getStatus() != null) {
            existing.setStatus(incoming.getStatus());
        }
        return 1;
    }

    private static ArticleMapper mapperProxy(InvocationHandler handler) {
        return (ArticleMapper) Proxy.newProxyInstance(
                ArticleMapper.class.getClassLoader(),
                new Class<?>[] {ArticleMapper.class},
                (proxy, method, args) -> {
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("toString".equals(method.getName())) {
                        return "ArticleMapperProxy";
                    }
                    return handler.invoke(proxy, method, args);
                });
    }

    private static Object invokeMapper(ArticleMapper delegate, Method method, Object[] args) {
        try {
            return method.invoke(delegate, args);
        } catch (InvocationTargetException exception) {
            Throwable cause = exception.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException(cause);
        } catch (IllegalAccessException exception) {
            throw new IllegalStateException(exception);
        }
    }
}
