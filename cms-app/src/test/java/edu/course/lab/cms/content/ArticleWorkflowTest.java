
package edu.course.lab.cms.content;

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
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArticleWorkflowTest {
    private final LinkedHashMap<Long, edu.course.lab.cms.content.model.Article> articles = new LinkedHashMap<>();
    private final List<ReviewRecord> reviews = new ArrayList<>();
    private InMemoryContentSupport.RecordingAudit audit;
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
        var catalog = InMemoryContentSupport.catalog(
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
}
