
package edu.course.lab.cms.content;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import edu.course.lab.cms.content.mapper.ArticleMapper;
import edu.course.lab.cms.content.mapper.ReviewRecordMapper;
import edu.course.lab.cms.content.model.Article;
import edu.course.lab.cms.content.model.ArticleStatus;
import edu.course.lab.cms.content.model.ReviewRecord;
import edu.course.lab.cms.content.model.VisibilityScope;
import edu.course.lab.cms.content.spi.CategoryCatalog;
import edu.course.lab.cms.content.spi.CategoryView;
import edu.course.lab.cms.content.spi.LabTypeCatalog;
import edu.course.lab.cms.platform.audit.AuditService;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

final class InMemoryContentSupport {
    private InMemoryContentSupport() {
    }

    static ArticleMapper articles(Map<Long, Article> store) {
        return proxy(ArticleMapper.class, new ArticleHandler(store));
    }

    static ReviewRecordMapper reviews(List<ReviewRecord> store) {
        return proxy(ReviewRecordMapper.class, new ReviewHandler(store));
    }

    static RecordingAudit audit() {
        return new RecordingAudit();
    }

    static MemoryCatalog catalog(CategoryView... items) {
        return new MemoryCatalog(List.of(items), Set.of(1L, 2L));
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }

    static final class MemoryCatalog implements CategoryCatalog, LabTypeCatalog {
        private final Map<Long, CategoryView> categories = new LinkedHashMap<>();
        private final Set<Long> labTypes;

        MemoryCatalog(List<CategoryView> categories, Set<Long> labTypes) {
            for (CategoryView item : categories) {
                this.categories.put(item.id(), item);
            }
            this.labTypes = labTypes;
        }

        @Override
        public Optional<CategoryView> findById(long categoryId) {
            return Optional.ofNullable(categories.get(categoryId));
        }

        @Override
        public boolean isPublishable(long categoryId) {
            Long current = categoryId;
            for (int depth = 0; depth < 64 && current != null && current != 0L; depth++) {
                CategoryView item = categories.get(current);
                if (item == null || !item.enabled()) {
                    return false;
                }
                current = item.parentId();
            }
            return current != null && current == 0L;
        }

        @Override
        public List<Long> effectiveCategoryIds(long parentId) {
            List<Long> ids = new ArrayList<>();
            if (parentId == 0) {
                for (CategoryView item : categories.values()) {
                    if (isPublishable(item.id())) {
                        ids.add(item.id());
                    }
                }
                return ids;
            }
            if (!isPublishable(parentId)) {
                return List.of();
            }
            ids.add(parentId);
            append(parentId, ids);
            return ids;
        }

        private void append(long parentId, List<Long> ids) {
            for (CategoryView item : categories.values()) {
                if (item.parentId() == parentId && isPublishable(item.id())) {
                    ids.add(item.id());
                    append(item.id(), ids);
                }
            }
        }

        @Override
        public boolean isValid(Long labTypeId) {
            return labTypeId == null || labTypes.contains(labTypeId);
        }
    }

    static final class RecordingAudit extends AuditService {
        final List<String> events = new ArrayList<>();

        RecordingAudit() {
            super(null);
        }

        @Override
        public void recordSuccess(long actorId, String action, String targetType, long targetId) {
            events.add("SUCCESS:" + action + ":" + targetId);
        }

        @Override
        public void recordFailure(long actorId, String action, String targetType, long targetId) {
            events.add("FAILURE:" + action + ":" + targetId);
        }
    }

    private static final class ArticleHandler implements InvocationHandler {
        private final Map<Long, Article> store;
        private final AtomicLong nextId = new AtomicLong(1);

        ArticleHandler(Map<Long, Article> store) {
            this.store = store;
            store.keySet().stream().mapToLong(Long::longValue).max().ifPresent(max -> nextId.set(max + 1));
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            return switch (method.getName()) {
                case "insert" -> insert((Article) args[0]);
                case "selectById" -> copy(store.get(toLong(args[0])));
                case "updateById" -> update((Article) args[0]);
                case "deleteById" -> delete(toLong(args[0]));
                case "casUpdateDraft" -> casUpdateDraft(args);
                case "casSoftDelete" -> casSoftDelete(args);
                case "casStatus" -> cas(args);
                case "searchVisible" -> search(args);
                case "selectPage" -> selectPage(args);
                case "selectCount" -> selectCount(args[0]);
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                case "toString" -> "InMemoryArticleMapper";
                default -> throw new UnsupportedOperationException(method.toString());
            };
        }

        private int insert(Article article) {
            if (article.getId() == null) {
                article.setId(nextId.getAndIncrement());
            }
            if (article.getDeleted() == null) {
                article.setDeleted(0);
            }
            store.put(article.getId(), copy(article));
            return 1;
        }

        private int update(Article article) {
            Article existing = store.get(article.getId());
            if (existing == null || isDeleted(existing)) {
                return 0;
            }
            store.put(article.getId(), copy(article));
            return 1;
        }

        private int delete(long id) {
            Article existing = store.get(id);
            if (existing == null || isDeleted(existing)) {
                return 0;
            }
            existing.setDeleted(1);
            return 1;
        }

        private int casUpdateDraft(Object[] args) {
            long id = toLong(args[0]);
            long authorId = toLong(args[1]);
            ArticleStatus expected = (ArticleStatus) args[2];
            Article existing = store.get(id);
            if (existing == null || isDeleted(existing) || existing.getStatus() != expected
                    || existing.getAuthorId() == null || existing.getAuthorId() != authorId) {
                return 0;
            }
            existing.setTitle((String) args[3]);
            existing.setBody((String) args[4]);
            existing.setCategoryId(toLong(args[5]));
            existing.setVisibility((VisibilityScope) args[6]);
            existing.setTargetLabTypeId((Long) args[7]);
            return 1;
        }

        private int casSoftDelete(Object[] args) {
            long id = toLong(args[0]);
            long authorId = toLong(args[1]);
            ArticleStatus expected = (ArticleStatus) args[2];
            Article existing = store.get(id);
            if (existing == null || isDeleted(existing) || existing.getStatus() != expected
                    || existing.getStatus() == ArticleStatus.PUBLISHED
                    || existing.getAuthorId() == null || existing.getAuthorId() != authorId) {
                return 0;
            }
            existing.setDeleted(1);
            return 1;
        }

        private int cas(Object[] args) {
            long id = (Long) args[0];
            ArticleStatus expected = (ArticleStatus) args[1];
            ArticleStatus next = (ArticleStatus) args[2];
            LocalDateTime publishedAt = (LocalDateTime) args[3];
            Article existing = store.get(id);
            if (existing == null || isDeleted(existing) || existing.getStatus() != expected) {
                return 0;
            }
            existing.setStatus(next);
            existing.setPublishedAt(publishedAt);
            return 1;
        }

        private List<Article> search(Object[] args) {
            Page<Article> page = (Page<Article>) args[0];
            Long labTypeId = (Long) args[1];
            @SuppressWarnings("unchecked")
            List<Long> categoryIds = (List<Long>) args[2];
            String keywordLike = (String) args[3];
            LocalDateTime from = (LocalDateTime) args[4];
            LocalDateTime to = (LocalDateTime) args[5];
            String keyword = unwrapLike(keywordLike);
            List<Article> matched = store.values().stream()
                    .filter(article -> !isDeleted(article))
                    .filter(article -> article.getStatus() == ArticleStatus.PUBLISHED)
                    .filter(article -> categoryIds.contains(article.getCategoryId()))
                    .filter(article -> article.getVisibility() == VisibilityScope.ALL
                            || (article.getVisibility() == VisibilityScope.LAB_TYPE
                            && labTypeId != null && labTypeId.equals(article.getTargetLabTypeId())))
                    .filter(article -> keyword == null
                            || contains(article.getTitle(), keyword)
                            || contains(article.getBody(), keyword))
                    .filter(article -> from == null
                            || (article.getPublishedAt() != null && !article.getPublishedAt().isBefore(from)))
                    .filter(article -> to == null
                            || (article.getPublishedAt() != null && article.getPublishedAt().isBefore(to)))
                    .sorted(Comparator.comparing(Article::getPublishedAt, Comparator.nullsLast(Comparator.reverseOrder()))
                            .thenComparing(Article::getId, Comparator.reverseOrder()))
                    .map(ArticleHandler::copy)
                    .collect(Collectors.toList());
            page.setTotal(matched.size());
            int start = (int) ((page.getCurrent() - 1) * page.getSize());
            if (start >= matched.size()) {
                return List.of();
            }
            int end = Math.min(start + (int) page.getSize(), matched.size());
            return matched.subList(start, end);
        }

        @SuppressWarnings("unchecked")
        private IPage<Article> selectPage(Object[] args) {
            Page<Article> page = (Page<Article>) args[0];
            List<Article> matched = store.values().stream()
                    .filter(article -> !isDeleted(article))
                    .map(ArticleHandler::copy)
                    .collect(Collectors.toList());
            if (args[1] instanceof LambdaQueryWrapper<?>) {
                // 测试里只按需要过滤作者/状态，完整 wrapper 解析过于沉重，由调用方直接使用 search/select
            }
            page.setTotal(matched.size());
            page.setRecords(matched);
            return page;
        }

        private long selectCount(Object wrapper) {
            return store.values().stream().filter(article -> !isDeleted(article)).count();
        }

        private static boolean isDeleted(Article article) {
            return article.getDeleted() != null && article.getDeleted() != 0;
        }

        private static Article copy(Article source) {
            if (source == null || isDeleted(source)) {
                return null;
            }
            Article copy = new Article();
            copy.setId(source.getId());
            copy.setTitle(source.getTitle());
            copy.setBody(source.getBody());
            copy.setAuthorId(source.getAuthorId());
            copy.setCategoryId(source.getCategoryId());
            copy.setVisibility(source.getVisibility());
            copy.setTargetLabTypeId(source.getTargetLabTypeId());
            copy.setStatus(source.getStatus());
            copy.setPublishedAt(source.getPublishedAt());
            copy.setDeleted(source.getDeleted());
            copy.setCreatedAt(source.getCreatedAt());
            copy.setUpdatedAt(source.getUpdatedAt());
            return copy;
        }

        private static long toLong(Object value) {
            return ((Number) value).longValue();
        }

        private static String unwrapLike(String keywordLike) {
            if (keywordLike == null || keywordLike.length() < 2) {
                return keywordLike;
            }
            if (keywordLike.startsWith("%") && keywordLike.endsWith("%")) {
                return keywordLike.substring(1, keywordLike.length() - 1)
                        .replace("\\%", "%")
                        .replace("\\_", "_")
                        .replace("\\\\", "\\");
            }
            return keywordLike;
        }

        private static boolean contains(String text, String keyword) {
            return text != null && text.contains(keyword);
        }
    }

    private static final class ReviewHandler implements InvocationHandler {
        private final List<ReviewRecord> store;
        private final AtomicLong nextId = new AtomicLong(1);

        ReviewHandler(List<ReviewRecord> store) {
            this.store = store;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            if ("insert".equals(method.getName())) {
                ReviewRecord record = (ReviewRecord) args[0];
                if (record.getId() == null) {
                    record.setId(nextId.getAndIncrement());
                }
                store.add(record);
                return 1;
            }
            if ("equals".equals(method.getName())) {
                return proxy == args[0];
            }
            if ("hashCode".equals(method.getName())) {
                return System.identityHashCode(proxy);
            }
            throw new UnsupportedOperationException(method.toString());
        }
    }
}
