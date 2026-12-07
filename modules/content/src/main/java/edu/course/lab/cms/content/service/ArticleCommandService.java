package edu.course.lab.cms.content.service;

import edu.course.lab.cms.content.model.Article;
import edu.course.lab.cms.content.model.ArticleStatus;
import edu.course.lab.cms.content.model.VisibilityScope;
import edu.course.lab.cms.content.mapper.ArticleMapper;
import edu.course.lab.cms.content.web.PublishBatchRequest;
import edu.course.lab.cms.content.web.ReviewRequest;
import edu.course.lab.cms.content.model.ReviewResult;
import edu.course.lab.cms.content.model.ReviewRecord;
import edu.course.lab.cms.content.mapper.ReviewRecordMapper;
import edu.course.lab.cms.content.spi.CategoryCatalog;
import edu.course.lab.cms.content.spi.LabTypeCatalog;
import edu.course.lab.cms.content.support.ContentExceptions;
import edu.course.lab.cms.content.web.ArticleDraftRequest;
import edu.course.lab.cms.platform.api.ApiException;
import edu.course.lab.cms.content.web.ArticleView;
import edu.course.lab.cms.platform.audit.AuditConstants;
import edu.course.lab.cms.platform.audit.AuditService;
import edu.course.lab.cms.platform.session.CurrentUser;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ArticleCommandService {
    private final ArticleMapper articles;
    private final ReviewRecordMapper reviews;
    private final CategoryCatalog categories;
    private final LabTypeCatalog labTypes;
    private final AuditService audit;

    public ArticleCommandService(ArticleMapper articles, ReviewRecordMapper reviews,
            CategoryCatalog categories, LabTypeCatalog labTypes, AuditService audit) {
        this.articles = articles;
        this.reviews = reviews;
        this.categories = categories;
        this.labTypes = labTypes;
        this.audit = audit;
    }

    @Transactional
    public ArticleView create(CurrentUser user, ArticleDraftRequest request) {
        DraftContent draft = normalizeDraft(request);
        Article article = new Article();
        article.setTitle(draft.title());
        article.setBody(draft.body());
        article.setAuthorId(user.userId());
        article.setCategoryId(draft.categoryId());
        article.setVisibility(draft.visibility());
        article.setTargetLabTypeId(draft.targetLabTypeId());
        article.setStatus(ArticleStatus.DRAFT);
        article.setDeleted(0);
        articles.insert(article);
        return ArticleView.from(articles.selectById(article.getId()));
    }

    @Transactional
    public ArticleView update(CurrentUser user, long articleId, ArticleDraftRequest request) {
        Article article = requireOwnEditable(user, articleId);
        DraftContent draft = normalizeDraft(request);
        int updated = articles.casUpdateDraft(
                articleId,
                user.userId(),
                article.getStatus(),
                draft.title(),
                draft.body(),
                draft.categoryId(),
                draft.visibility(),
                draft.targetLabTypeId());
        if (updated != 1) {
            throw ContentExceptions.conflict("编辑失败，文章状态已变化");
        }
        return ArticleView.from(articles.selectById(articleId));
    }

    @Transactional
    public void delete(CurrentUser user, long articleId) {
        Article article = requireOwned(user, articleId);
        if (article.getStatus() == ArticleStatus.PUBLISHED) {
            throw ContentExceptions.conflict("已发布文章必须先下架再删除");
        }
        int deleted = articles.casSoftDelete(articleId, user.userId(), article.getStatus());
        if (deleted != 1) {
            throw ContentExceptions.conflict("删除失败，文章状态已变化");
        }
    }

    @Transactional
    public ArticleView submit(CurrentUser user, long articleId) {
        Article article = requireOwned(user, articleId);
        if (article.getStatus() != ArticleStatus.DRAFT && article.getStatus() != ArticleStatus.RETURNED) {
            throw ContentExceptions.conflict("只有草稿或退回稿可以提交审核");
        }
        casOrConflict(articleId, article.getStatus(), ArticleStatus.IN_REVIEW, article.getPublishedAt(),
                "提交失败，文章状态已变化");
        return ArticleView.from(articles.selectById(articleId));
    }

    @Transactional
    public ArticleView review(CurrentUser user, long articleId, ReviewRequest request) {
        if (request.getResult() == null) {
            throw ContentExceptions.badRequest("REVIEW_RESULT_REQUIRED", "必须指定审核结果");
        }
        String reason = request.getReason() == null ? null : request.getReason().strip();
        if (reason != null && reason.isEmpty()) {
            reason = null;
        }
        if (request.getResult() == ReviewResult.RETURNED && reason == null) {
            throw ContentExceptions.badRequest("REVIEW_REASON_REQUIRED", "退回必须填写理由");
        }
        if (reason != null && reason.length() > 500) {
            throw ContentExceptions.badRequest("REVIEW_REASON_TOO_LONG", "审核理由不能超过 500 个字符");
        }
        Article article = articles.selectById(articleId);
        if (article == null) {
            throw ContentExceptions.notFound();
        }
        if (article.getStatus() != ArticleStatus.IN_REVIEW) {
            throw ContentExceptions.conflict("只能审核待审核稿件");
        }
        ArticleStatus next = request.getResult() == ReviewResult.APPROVED
                ? ArticleStatus.APPROVED
                : ArticleStatus.RETURNED;
        casOrConflict(articleId, ArticleStatus.IN_REVIEW, next, article.getPublishedAt(),
                "审核失败，文章已被处理或状态已变化");
        ReviewRecord record = new ReviewRecord();
        record.setArticleId(articleId);
        record.setReviewerId(user.userId());
        record.setResult(request.getResult());
        record.setReason(reason);
        reviews.insert(record);
        audit.recordSuccess(
                user.userId(),
                request.getResult() == ReviewResult.APPROVED
                        ? AuditConstants.ACTION_APPROVE
                        : AuditConstants.ACTION_RETURN,
                AuditConstants.TARGET_ARTICLE,
                articleId);
        return ArticleView.from(articles.selectById(articleId));
    }

    @Transactional
    public ArticleView publish(CurrentUser user, long articleId) {
        Article article = requireExisting(articleId);
        assertReadyToPublish(article);
        casOrConflict(articleId, ArticleStatus.APPROVED, ArticleStatus.PUBLISHED, LocalDateTime.now(ZoneOffset.UTC),
                "发布失败，文章状态已变化");
        audit.recordSuccess(user.userId(), AuditConstants.ACTION_PUBLISH, AuditConstants.TARGET_ARTICLE, articleId);
        return ArticleView.from(articles.selectById(articleId));
    }

    @Transactional
    public ArticleView offline(CurrentUser user, long articleId) {
        Article article = requireExisting(articleId);
        if (article.getStatus() != ArticleStatus.PUBLISHED) {
            throw ContentExceptions.conflict("只能下架已发布的文章");
        }
        casOrConflict(articleId, ArticleStatus.PUBLISHED, ArticleStatus.OFFLINE, article.getPublishedAt(),
                "下架失败，文章状态已变化");
        audit.recordSuccess(user.userId(), AuditConstants.ACTION_OFFLINE, AuditConstants.TARGET_ARTICLE, articleId);
        return ArticleView.from(articles.selectById(articleId));
    }

    @Transactional
    public List<ArticleView> publishBatch(CurrentUser user, PublishBatchRequest request) {
        List<Long> articleIds = new ArrayList<>(new LinkedHashSet<>(request.getArticleIds()));
        if (articleIds.size() != request.getArticleIds().size()) {
            throw ContentExceptions.badRequest("DUPLICATE_ARTICLE_ID", "批量发布不能包含重复的文章 ID");
        }
        List<Article> batch = new ArrayList<>();
        for (Long articleId : articleIds) {
            try {
                Article article = requireExisting(articleId);
                assertReadyToPublish(article);
                batch.add(article);
            } catch (ApiException exception) {
                throw wrapBatchFailure(exception, articleId);
            }
        }
        List<ArticleView> published = new ArrayList<>();
        for (Article article : batch) {
            try {
                published.add(publish(user, article.getId()));
            } catch (ApiException exception) {
                throw wrapBatchFailure(exception, article.getId());
            }
        }
        return published;
    }

    static final class FailedArticleException extends ApiException {
        private final long articleId;

        FailedArticleException(ApiException source, long articleId) {
            super(source.status(), source.code(), source.getMessage());
            this.articleId = articleId;
        }

        long articleId() {
            return articleId;
        }
    }

    private static ApiException wrapBatchFailure(ApiException exception, long articleId) {
        if (exception instanceof FailedArticleException) {
            return exception;
        }
        return new FailedArticleException(exception, articleId);
    }

    void assertReadyToPublish(Article article) {
        if (article.getStatus() != ArticleStatus.APPROVED) {
            throw ContentExceptions.conflict("只有审核通过的文章可以发布");
        }
        if (!categories.isPublishable(article.getCategoryId())) {
            throw ContentExceptions.conflict("分类无效或已被停用，不能发布");
        }
        if (article.getVisibility() == VisibilityScope.LAB_TYPE) {
            if (article.getTargetLabTypeId() == null || !labTypes.isValid(article.getTargetLabTypeId())) {
                throw ContentExceptions.conflict("目标实验室类别无效，不能发布");
            }
        }
    }

    private Article requireExisting(long articleId) {
        Article article = articles.selectById(articleId);
        if (article == null) {
            throw ContentExceptions.notFound();
        }
        return article;
    }

    private int casOrConflict(long articleId, ArticleStatus expected, ArticleStatus next,
            LocalDateTime publishedAt, String message) {
        int updated = articles.casStatus(articleId, expected, next, publishedAt);
        if (updated != 1) {
            throw ContentExceptions.conflict(message);
        }
        return updated;
    }

    private DraftContent normalizeDraft(ArticleDraftRequest request) {
        if (request.getTitle() == null || request.getTitle().isBlank()) {
            throw ContentExceptions.badRequest("TITLE_REQUIRED", "标题不能为空");
        }
        String title = request.getTitle().strip();
        if (title.length() > 200) {
            throw ContentExceptions.badRequest("TITLE_TOO_LONG", "标题不能超过 200 个字符");
        }
        if (request.getBody() == null || request.getBody().isBlank()) {
            throw ContentExceptions.badRequest("BODY_REQUIRED", "正文不能为空");
        }
        if (request.getVisibility() == null) {
            throw ContentExceptions.badRequest("VISIBILITY_REQUIRED", "必须指定可见范围");
        }
        if (request.getCategoryId() == null || categories.findById(request.getCategoryId()).isEmpty()) {
            throw ContentExceptions.badRequest("CATEGORY_NOT_FOUND", "分类不存在");
        }
        Long targetLabTypeId = null;
        if (request.getVisibility() == VisibilityScope.LAB_TYPE) {
            if (request.getTargetLabTypeId() == null) {
                throw ContentExceptions.badRequest("LAB_TYPE_REQUIRED", "定向通报必须指定目标实验室类别");
            }
            if (!labTypes.isValid(request.getTargetLabTypeId())) {
                throw ContentExceptions.badRequest("LAB_TYPE_INVALID", "目标实验室类别无效");
            }
            targetLabTypeId = request.getTargetLabTypeId();
        } else if (request.getTargetLabTypeId() != null) {
            throw ContentExceptions.badRequest("LAB_TYPE_NOT_ALLOWED", "全体可见的通报不能指定目标实验室类别");
        }
        return new DraftContent(title, request.getBody().strip(), request.getCategoryId(),
                request.getVisibility(), targetLabTypeId);
    }

    private Article requireOwned(CurrentUser user, long articleId) {
        Article article = articles.selectById(articleId);
        if (article == null) {
            throw ContentExceptions.notFound();
        }
        if (article.getAuthorId() != user.userId()) {
            throw ContentExceptions.notFound();
        }
        return article;
    }

    private Article requireOwnEditable(CurrentUser user, long articleId) {
        Article article = requireOwned(user, articleId);
        if (article.getStatus() != ArticleStatus.DRAFT && article.getStatus() != ArticleStatus.RETURNED) {
            throw ContentExceptions.conflict("只能编辑自己的草稿或被退回稿件");
        }
        return article;
    }

    private record DraftContent(
            String title,
            String body,
            long categoryId,
            VisibilityScope visibility,
            Long targetLabTypeId) {
    }
}
