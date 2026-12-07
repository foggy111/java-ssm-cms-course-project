package edu.course.lab.cms.content;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import edu.course.lab.cms.content.service.ArticleCommandGateway;
import edu.course.lab.cms.content.service.ArticleCommandService;
import edu.course.lab.cms.content.service.ArticleQueryService;
import edu.course.lab.cms.content.support.ContentAuth;
import edu.course.lab.cms.content.web.AdminArticleController;
import edu.course.lab.cms.content.web.ArticleController;
import edu.course.lab.cms.content.web.ArticleSearchQuery;
import edu.course.lab.cms.content.web.ArticleView;
import edu.course.lab.cms.platform.api.ApiExceptionHandler;
import edu.course.lab.cms.platform.api.PageResult;
import edu.course.lab.cms.platform.session.CurrentUser;
import edu.course.lab.cms.platform.session.CurrentUserProvider;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.hibernate.validator.messageinterpolation.ParameterMessageInterpolator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ArticleControllerTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void anonymousReaderGets401() throws Exception {
        var users = new StaticListableBeanFactory();
        try (var validator = validator()) {
            var response = readerMvc(users, validator)
                    .perform(get("/api/articles"))
                    .andExpect(status().isUnauthorized())
                    .andReturn().getResponse();
            assertEquals("UNAUTHENTICATED", json.readTree(response.getContentAsByteArray()).path("code").asText());
        }
    }

    @Test
    void missingProviderGets401OnAdminCreate() throws Exception {
        var users = new StaticListableBeanFactory();
        try (var validator = validator()) {
            var response = adminMvc(users, validator)
                    .perform(post("/api/admin/articles")
                            .contentType("application/json")
                            .content("""
                                    {"title":"草稿","body":"正文","categoryId":106,"visibility":"ALL"}
                                    """))
                    .andExpect(status().isUnauthorized())
                    .andReturn().getResponse();
            assertEquals("UNAUTHENTICATED", json.readTree(response.getContentAsByteArray()).path("code").asText());
        }
    }

    @Test
    void readerCannotCreateOrReview() throws Exception {
        try (var validator = validator()) {
            var mvc = adminMvc(usersWith(Set.of()), validator);
            var create = mvc.perform(post("/api/admin/articles")
                            .contentType("application/json")
                            .content("""
                                    {"title":"草稿","body":"正文","categoryId":106,"visibility":"ALL"}
                                    """))
                    .andExpect(status().isForbidden())
                    .andReturn().getResponse();
            assertEquals("FORBIDDEN", json.readTree(create.getContentAsByteArray()).path("code").asText());

            var review = mvc.perform(post("/api/admin/articles/1/review")
                            .contentType("application/json")
                            .content("""
                                    {"result":"APPROVED"}
                                    """))
                    .andExpect(status().isForbidden())
                    .andReturn().getResponse();
            assertEquals("FORBIDDEN", json.readTree(review.getContentAsByteArray()).path("code").asText());
        }
    }

    @Test
    void loggedInReaderCanOpenList() throws Exception {
        try (var validator = validator()) {
            var response = readerMvc(usersWith(Set.of()), validator)
                    .perform(get("/api/articles").param("page", "1").param("size", "20"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse();
            var body = json.readTree(response.getContentAsByteArray());
            assertEquals("OK", body.path("code").asText());
            assertEquals(0, body.path("data").path("total").asLong());
        }
    }

    @Test
    void pageAndSizeOutsideContractAreRejected() throws Exception {
        try (var validator = validator()) {
            var mvc = readerMvc(usersWith(Set.of()), validator);
            assertEquals("VALIDATION_FAILED", errorCode(mvc.perform(get("/api/articles").param("size", "101"))
                    .andExpect(status().isBadRequest())));
            assertEquals("VALIDATION_FAILED", errorCode(mvc.perform(get("/api/articles").param("size", "0"))
                    .andExpect(status().isBadRequest())));
            assertEquals("VALIDATION_FAILED", errorCode(mvc.perform(get("/api/articles").param("page", "0"))
                    .andExpect(status().isBadRequest())));
            var ok = mvc.perform(get("/api/articles").param("page", "1").param("size", "100"))
                    .andExpect(status().isOk())
                    .andReturn().getResponse();
            assertEquals(100, json.readTree(ok.getContentAsByteArray()).path("data").path("size").asLong());
        }
    }

    @Test
    void reviewWithoutResultIsValidationFailure() throws Exception {
        try (var validator = validator()) {
            var response = adminMvc(usersWith(Set.of(ContentPermissions.ARTICLE_REVIEW)), validator)
                    .perform(post("/api/admin/articles/1/review")
                            .contentType("application/json")
                            .content("""
                                    {"reason":"缺少结果"}
                                    """))
                    .andExpect(status().isBadRequest())
                    .andReturn().getResponse();
            assertEquals("VALIDATION_FAILED", json.readTree(response.getContentAsByteArray()).path("code").asText());
        }
    }

    private String errorCode(org.springframework.test.web.servlet.ResultActions actions) throws Exception {
        return json.readTree(actions.andReturn().getResponse().getContentAsByteArray()).path("code").asText();
    }

    private static StaticListableBeanFactory usersWith(Set<String> permissions) {
        var users = new StaticListableBeanFactory();
        users.addBean("currentUserProvider", (CurrentUserProvider) () ->
                Optional.of(new CurrentUser(4L, 2L, permissions)));
        return users;
    }

    private static LocalValidatorFactoryBean validator() {
        var validator = new LocalValidatorFactoryBean();
        validator.setMessageInterpolator(new ParameterMessageInterpolator());
        validator.afterPropertiesSet();
        return validator;
    }

    private static MockMvc readerMvc(StaticListableBeanFactory users, LocalValidatorFactoryBean validator) {
        var queries = new ArticleQueryService(null, null) {
            @Override
            public PageResult<ArticleView> listVisible(CurrentUser user, ArticleSearchQuery query) {
                return new PageResult<>(List.of(), query.getPage(), query.getSize(), 0);
            }
        };
        return standalone(new ArticleController(queries, new ContentAuth(users.getBeanProvider(CurrentUserProvider.class))),
                validator);
    }

    private static MockMvc adminMvc(StaticListableBeanFactory users, LocalValidatorFactoryBean validator) {
        ArticleCommandService commands = null;
        ArticleCommandGateway gateway = null;
        ArticleQueryService queries = null;
        return standalone(new AdminArticleController(commands, gateway, queries,
                new ContentAuth(users.getBeanProvider(CurrentUserProvider.class))), validator);
    }

    private static MockMvc standalone(Object controller, LocalValidatorFactoryBean validator) {
        var mapper = new ObjectMapper();
        mapper.registerModule(new JavaTimeModule());
        mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .setValidator(validator)
                .build();
    }
}
