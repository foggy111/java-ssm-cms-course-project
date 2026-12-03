
package edu.course.lab.cms.content.service;

import edu.course.lab.cms.content.model.ReviewResult;
import edu.course.lab.cms.content.web.ArticleView;
import edu.course.lab.cms.content.web.PublishBatchRequest;
import edu.course.lab.cms.content.web.ReviewRequest;
import edu.course.lab.cms.platform.audit.AuditConstants;
import edu.course.lab.cms.platform.audit.AuditService;
import edu.course.lab.cms.platform.session.CurrentUser;
import java.util.List;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** 在业务事务外写入失败审计，避免失败记录被业务回滚带走。 */
@Service
public class ArticleCommandGateway {
    private static final Logger LOGGER = LoggerFactory.getLogger(ArticleCommandGateway.class);

    private final ArticleCommandService commands;
    private final AuditService audit;

    public ArticleCommandGateway(ArticleCommandService commands, AuditService audit) {
        this.commands = commands;
        this.audit = audit;
    }

    public ArticleView review(CurrentUser user, long articleId, ReviewRequest request) {
        String action = request.getResult() == ReviewResult.APPROVED
                ? AuditConstants.ACTION_APPROVE
                : AuditConstants.ACTION_RETURN;
        return call(user.userId(), action, articleId, () -> commands.review(user, articleId, request));
    }

    public ArticleView publish(CurrentUser user, long articleId) {
        return call(user.userId(), AuditConstants.ACTION_PUBLISH, articleId,
                () -> commands.publish(user, articleId));
    }

    public List<ArticleView> publishBatch(CurrentUser user, PublishBatchRequest request) {
        try {
            return commands.publishBatch(user, request);
        } catch (RuntimeException exception) {
            Long targetId = failedArticleId(exception, request);
            if (targetId != null) {
                try {
                    audit.recordFailure(user.userId(), AuditConstants.ACTION_PUBLISH,
                            AuditConstants.TARGET_ARTICLE, targetId);
                } catch (RuntimeException auditException) {
                    LOGGER.error("写入失败审计记录失败, action={}, targetId={}",
                            AuditConstants.ACTION_PUBLISH, targetId, auditException);
                }
            }
            throw exception;
        }
    }

    private static Long failedArticleId(RuntimeException exception, PublishBatchRequest request) {
        if (exception instanceof ArticleCommandService.FailedArticleException failed) {
            return failed.articleId();
        }
        if (request == null || request.getArticleIds() == null) {
            return null;
        }
        for (Long articleId : request.getArticleIds()) {
            if (articleId != null) {
                return articleId;
            }
        }
        return null;
    }

    public ArticleView offline(CurrentUser user, long articleId) {
        return call(user.userId(), AuditConstants.ACTION_OFFLINE, articleId,
                () -> commands.offline(user, articleId));
    }

    private <T> T call(long actorId, String action, long targetId, Supplier<T> body) {
        try {
            return body.get();
        } catch (RuntimeException exception) {
            try {
                audit.recordFailure(actorId, action, AuditConstants.TARGET_ARTICLE, targetId);
            } catch (RuntimeException auditException) {
                LOGGER.error("写入失败审计记录失败, action={}, targetId={}", action, targetId, auditException);
            }
            throw exception;
        }
    }
}
