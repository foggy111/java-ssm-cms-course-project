
package edu.course.lab.cms.content;

import edu.course.lab.cms.content.mapper.ArticleMapper;
import edu.course.lab.cms.content.model.Article;
import edu.course.lab.cms.content.model.ArticleStatus;
import edu.course.lab.cms.content.model.VisibilityScope;
import edu.course.lab.cms.content.service.ArticleQueryService;
import edu.course.lab.cms.content.spi.CategoryView;
import edu.course.lab.cms.content.web.ArticleSearchQuery;
import edu.course.lab.cms.platform.api.ApiException;
import edu.course.lab.cms.platform.session.CurrentUser;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArticleVisibilityTest {
    private final LinkedHashMap<Long, Article> store = new LinkedHashMap<>();
    private ArticleQueryService queries;
    private final CurrentUser mechReader = new CurrentUser(4L, 1L, Set.of());
    private final CurrentUser otherReader = new CurrentUser(5L, 2L, Set.of());
    private long bulletinId;
    private long openId;
    private long offlinedId;

    @BeforeEach
    void setUp() {
        var catalog = InMemoryContentSupport.catalog(
                new CategoryView(3, 0, "安全通报", 30, true),
                new CategoryView(105, 3, "化学类通报", 10, true),
                new CategoryView(106, 3, "机电类通报", 20, true),
                new CategoryView(107, 3, "停用通报", 30, false));
        queries = new ArticleQueryService(InMemoryContentSupport.articles(store), catalog);

        bulletinId = put(published(11, "机电类设备防护通报", 106, VisibilityScope.LAB_TYPE, 1L,
                LocalDateTime.of(2026, 11, 20, 8, 0)));
        openId = put(published(12, "全校实验室防火须知", 105, VisibilityScope.ALL, null,
                LocalDateTime.of(2026, 11, 21, 8, 0)));
        offlinedId = put(published(13, "已下架通报", 106, VisibilityScope.ALL, null,
                LocalDateTime.of(2026, 11, 19, 8, 0)));
        store.get(offlinedId).setStatus(ArticleStatus.OFFLINE);
        put(published(14, "停用分类下的通报", 107, VisibilityScope.ALL, null,
                LocalDateTime.of(2026, 11, 22, 8, 0)));
    }

    @Test
    void electromechanicalBulletinIsHiddenFromOtherLabInListSearchAndDetail() {
        ArticleSearchQuery all = new ArticleSearchQuery();
        var mechList = queries.listVisible(mechReader, all);
        var otherList = queries.listVisible(otherReader, all);
        assertTrue(mechList.items().stream().anyMatch(item -> item.id() == bulletinId));
        assertTrue(otherList.items().stream().noneMatch(item -> item.id() == bulletinId));
        assertTrue(otherList.items().stream().anyMatch(item -> item.id() == openId));

        ArticleSearchQuery search = new ArticleSearchQuery();
        search.setKeyword("防护");
        assertEquals(1, queries.listVisible(mechReader, search).total());
        assertEquals(0, queries.listVisible(otherReader, search).total());

        assertEquals("机电类设备防护通报", queries.getVisible(mechReader, bulletinId).title());
        var hidden = assertThrows(ApiException.class, () -> queries.getVisible(otherReader, bulletinId));
        assertEquals(404, hidden.status().value());
        assertEquals("ARTICLE_NOT_FOUND", hidden.code());
    }

    @Test
    void offlinedArticleDisappearsFromListSearchAndDetail() {
        ArticleSearchQuery query = new ArticleSearchQuery();
        query.setKeyword("下架");
        assertEquals(0, queries.listVisible(mechReader, query).total());
        assertTrue(queries.listVisible(mechReader, new ArticleSearchQuery()).items()
                .stream().noneMatch(item -> item.id() == offlinedId));
        var missing = assertThrows(ApiException.class, () -> queries.getVisible(mechReader, offlinedId));
        assertEquals(404, missing.status().value());
    }

    @Test
    void keywordCategoryAndTimeFiltersShareVisibilityRules() {
        ArticleSearchQuery byCategory = new ArticleSearchQuery();
        byCategory.setCategoryId(3L);
        assertEquals(2, queries.listVisible(mechReader, byCategory).total());
        assertEquals(1, queries.listVisible(otherReader, byCategory).total());

        ArticleSearchQuery byTime = new ArticleSearchQuery();
        byTime.setFrom(LocalDateTime.of(2026, 11, 21, 0, 0));
        byTime.setTo(LocalDateTime.of(2026, 11, 22, 0, 0));
        assertEquals(1, queries.listVisible(mechReader, byTime).total());
        assertEquals(openId, queries.listVisible(mechReader, byTime).items().get(0).id());

        ArticleSearchQuery paged = new ArticleSearchQuery();
        paged.setPage(1);
        paged.setSize(1);
        var page = queries.listVisible(mechReader, paged);
        assertEquals(2, page.total());
        assertEquals(1, page.items().size());
        assertEquals(openId, page.items().get(0).id());
    }

    @Test
    void likeWildcardsInKeywordStayLiteral() throws Exception {
        put(published(21, "100% 完成率通报", 105, VisibilityScope.ALL, null,
                LocalDateTime.of(2026, 11, 23, 8, 0)));
        put(published(22, "A_B 接线通报", 105, VisibilityScope.ALL, null,
                LocalDateTime.of(2026, 11, 23, 9, 0)));
        put(published(23, "AXB 接线对照", 105, VisibilityScope.ALL, null,
                LocalDateTime.of(2026, 11, 23, 10, 0)));

        ArticleSearchQuery percent = new ArticleSearchQuery();
        percent.setKeyword("%");
        var percentHits = queries.listVisible(mechReader, percent);
        assertEquals(1, percentHits.total());
        assertEquals(21L, percentHits.items().get(0).id());

        ArticleSearchQuery underscore = new ArticleSearchQuery();
        underscore.setKeyword("_");
        var underscoreHits = queries.listVisible(mechReader, underscore);
        assertEquals(1, underscoreHits.total());
        assertEquals(22L, underscoreHits.items().get(0).id());

        ArticleSearchQuery slash = new ArticleSearchQuery();
        slash.setKeyword("\\");
        assertEquals(0, queries.listVisible(mechReader, slash).total());

        ArticleSearchQuery blank = new ArticleSearchQuery();
        blank.setKeyword("   ");
        assertEquals(queries.listVisible(mechReader, new ArticleSearchQuery()).total(),
                queries.listVisible(mechReader, blank).total());

        try (var input = ArticleMapper.class.getResourceAsStream("/mapper/content/ArticleMapper.xml")) {
            String xml = new String(input.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(xml.contains("LIKE #{keywordLike} ESCAPE '\\\\'"));
        }
    }

    @Test
    void timeRangeMustBeStrictlyIncreasing() {
        var time = LocalDateTime.of(2026, 11, 21, 0, 0);
        ArticleSearchQuery equal = new ArticleSearchQuery();
        equal.setFrom(time);
        equal.setTo(time);
        var sameInstant = assertThrows(ApiException.class, () -> queries.listVisible(mechReader, equal));
        assertEquals(400, sameInstant.status().value());
        assertEquals("INVALID_TIME_RANGE", sameInstant.code());

        ArticleSearchQuery reversed = new ArticleSearchQuery();
        reversed.setFrom(time.plusDays(1));
        reversed.setTo(time);
        assertEquals("INVALID_TIME_RANGE",
                assertThrows(ApiException.class, () -> queries.listVisible(mechReader, reversed)).code());
    }

    @Test
    void readerWithoutLabTypeSeesOnlyPublicArticles() {
        var noLab = new CurrentUser(8L, null, Set.of());
        var list = queries.listVisible(noLab, new ArticleSearchQuery());
        assertTrue(list.items().stream().noneMatch(item -> item.id() == bulletinId));
        assertTrue(list.items().stream().anyMatch(item -> item.id() == openId));
        assertEquals(404, assertThrows(ApiException.class, () -> queries.getVisible(noLab, bulletinId)).status().value());
    }

    private long put(Article article) {
        store.put(article.getId(), article);
        return article.getId();
    }

    private static Article published(long id, String title, long categoryId, VisibilityScope visibility,
            Long labTypeId, LocalDateTime publishedAt) {
        Article article = new Article();
        article.setId(id);
        article.setTitle(title);
        article.setBody(title + "正文");
        article.setAuthorId(2L);
        article.setCategoryId(categoryId);
        article.setVisibility(visibility);
        article.setTargetLabTypeId(labTypeId);
        article.setStatus(ArticleStatus.PUBLISHED);
        article.setPublishedAt(publishedAt);
        article.setDeleted(0);
        return article;
    }
}
