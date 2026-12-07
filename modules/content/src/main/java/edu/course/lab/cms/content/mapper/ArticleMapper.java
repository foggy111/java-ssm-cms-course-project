
package edu.course.lab.cms.content.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import edu.course.lab.cms.content.model.Article;
import edu.course.lab.cms.content.model.ArticleStatus;
import edu.course.lab.cms.content.model.VisibilityScope;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface ArticleMapper extends BaseMapper<Article> {
    int casUpdateDraft(
            @Param("articleId") long articleId,
            @Param("authorId") long authorId,
            @Param("expectedStatus") ArticleStatus expectedStatus,
            @Param("title") String title,
            @Param("body") String body,
            @Param("categoryId") long categoryId,
            @Param("visibility") VisibilityScope visibility,
            @Param("targetLabTypeId") Long targetLabTypeId);

    int casSoftDelete(
            @Param("articleId") long articleId,
            @Param("authorId") long authorId,
            @Param("expectedStatus") ArticleStatus expectedStatus);

    int casStatus(
            @Param("articleId") long articleId,
            @Param("expectedStatus") ArticleStatus expectedStatus,
            @Param("newStatus") ArticleStatus newStatus,
            @Param("publishedAt") LocalDateTime publishedAt);

    List<Article> searchVisible(
            Page<Article> page,
            @Param("labTypeId") Long labTypeId,
            @Param("categoryIds") List<Long> categoryIds,
            @Param("keywordLike") String keywordLike,
            @Param("publishedFrom") LocalDateTime publishedFrom,
            @Param("publishedTo") LocalDateTime publishedTo);
}
