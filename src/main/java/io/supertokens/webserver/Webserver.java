/*
 *    Copyright (c) 2020, VRAI Labs and/or its affiliates. All rights reserved.
 *
 *    This software is licensed under the Apache License, Version 2.0 (the
 *    "License") as published by the Apache Software Foundation.
 *
 *    You may not use this file except in compliance with the License. You may
 *    obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *    WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 *    License for the specific language governing permissions and limitations
 *    under the License.
 */

package io.supertokens.webserver;

import java.io.File;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.logging.Handler;
import java.util.logging.Logger;

import org.apache.catalina.LifecycleException;
import org.apache.catalina.LifecycleState;
import org.apache.catalina.connector.Connector;
import org.apache.catalina.core.StandardContext;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.valves.ErrorReportValve;
import org.apache.coyote.http11.Http11NioProtocol;
import org.apache.coyote.http2.Http2Protocol;
import org.apache.tomcat.util.http.fileupload.FileUtils;
import org.apache.tomcat.util.net.NioEndpoint;
import org.apache.tomcat.util.threads.TaskQueue;
import org.apache.tomcat.util.threads.TaskThreadFactory;
import org.apache.tomcat.util.threads.ThreadPoolExecutor;
import org.jetbrains.annotations.TestOnly;

import io.supertokens.Main;
import io.supertokens.OperatingSystem;
import io.supertokens.ResourceDistributor;
import io.supertokens.cliOptions.CLIOptions;
import io.supertokens.config.Config;
import io.supertokens.config.CoreConfig;
import io.supertokens.exceptions.QuitProgramException;
import io.supertokens.output.Logging;
import io.supertokens.pluginInterface.multitenancy.TenantIdentifier;
import io.supertokens.pluginInterface.multitenancy.exceptions.TenantOrAppNotFoundException;
import io.supertokens.webserver.api.accountlinking.CanCreatePrimaryUserAPI;
import io.supertokens.webserver.api.accountlinking.CanLinkAccountsAPI;
import io.supertokens.webserver.api.accountlinking.CreatePrimaryUserAPI;
import io.supertokens.webserver.api.accountlinking.LinkAccountsAPI;
import io.supertokens.webserver.api.accountlinking.UnlinkAccountAPI;
import io.supertokens.webserver.api.bulkimport.BulkImportAPI;
import io.supertokens.webserver.api.migration.MigrationBackfillProgressAPI;
import io.supertokens.webserver.api.migration.MigrationModeAPI;
import io.supertokens.webserver.api.bulkimport.CountBulkImportUsersAPI;
import io.supertokens.webserver.api.bulkimport.DeleteBulkImportUserAPI;
import io.supertokens.webserver.api.bulkimport.ImportUserAPI;
import io.supertokens.webserver.api.core.ActiveUsersCountAPI;
import io.supertokens.webserver.api.core.ApiVersionAPI;
import io.supertokens.webserver.api.core.ConfigAPI;
import io.supertokens.webserver.api.core.DeleteUserAPI;
import io.supertokens.webserver.api.core.EEFeatureFlagAPI;
import io.supertokens.webserver.api.core.GetUserByIdAPI;
import io.supertokens.webserver.api.core.GlobalRequestStatsAPI;
import io.supertokens.webserver.api.core.HelloAPI;
import io.supertokens.webserver.api.core.JWKSPublicAPI;
import io.supertokens.webserver.api.core.LicenseKeyAPI;
import io.supertokens.webserver.api.core.ListUsersByAccountInfoAPI;
import io.supertokens.webserver.api.core.LivezAPI;
import io.supertokens.webserver.api.core.NotFoundOrHelloAPI;
import io.supertokens.webserver.api.core.RequestStatsAPI;
import io.supertokens.webserver.api.core.SearchTagsAPI;
import io.supertokens.webserver.api.core.TelemetryAPI;
import io.supertokens.webserver.api.core.UsersAPI;
import io.supertokens.webserver.api.core.UsersCountAPI;
import io.supertokens.webserver.api.dashboard.DashboardSignInAPI;
import io.supertokens.webserver.api.dashboard.DashboardUserAPI;
import io.supertokens.webserver.api.dashboard.GetDashboardSessionsForUserAPI;
import io.supertokens.webserver.api.dashboard.GetDashboardUsersAPI;
import io.supertokens.webserver.api.dashboard.GetTenantCoreConfigForDashboardAPI;
import io.supertokens.webserver.api.dashboard.RevokeSessionAPI;
import io.supertokens.webserver.api.dashboard.VerifyDashboardUserSessionAPI;
import io.supertokens.webserver.api.emailpassword.ConsumeResetPasswordAPI;
import io.supertokens.webserver.api.emailpassword.GeneratePasswordResetTokenAPI;
import io.supertokens.webserver.api.emailpassword.ImportUserWithPasswordHashAPI;
import io.supertokens.webserver.api.emailpassword.ResetPasswordAPI;
import io.supertokens.webserver.api.emailpassword.SignInAPI;
import io.supertokens.webserver.api.emailpassword.SignUpAPI;
import io.supertokens.webserver.api.emailpassword.UserAPI;
import io.supertokens.webserver.api.emailverification.GenerateEmailVerificationTokenAPI;
import io.supertokens.webserver.api.emailverification.RevokeAllTokensForUserAPI;
import io.supertokens.webserver.api.emailverification.UnverifyEmailAPI;
import io.supertokens.webserver.api.emailverification.VerifyEmailAPI;
import io.supertokens.webserver.api.jwt.JWKSAPI;
import io.supertokens.webserver.api.jwt.JWTSigningAPI;
import io.supertokens.webserver.api.multitenancy.AssociateUserToTenantAPI;
import io.supertokens.webserver.api.multitenancy.CreateOrUpdateAppAPI;
import io.supertokens.webserver.api.multitenancy.CreateOrUpdateAppV2API;
import io.supertokens.webserver.api.multitenancy.CreateOrUpdateConnectionUriDomainAPI;
import io.supertokens.webserver.api.multitenancy.CreateOrUpdateConnectionUriDomainV2API;
import io.supertokens.webserver.api.multitenancy.CreateOrUpdateTenantOrGetTenantAPI;
import io.supertokens.webserver.api.multitenancy.CreateOrUpdateTenantOrGetTenantV2API;
import io.supertokens.webserver.api.multitenancy.DisassociateUserFromTenant;
import io.supertokens.webserver.api.multitenancy.ListAppsAPI;
import io.supertokens.webserver.api.multitenancy.ListAppsV2API;
import io.supertokens.webserver.api.multitenancy.ListConnectionUriDomainsAPI;
import io.supertokens.webserver.api.multitenancy.ListConnectionUriDomainsV2API;
import io.supertokens.webserver.api.multitenancy.ListTenantsAPI;
import io.supertokens.webserver.api.multitenancy.ListTenantsV2API;
import io.supertokens.webserver.api.multitenancy.RemoveAppAPI;
import io.supertokens.webserver.api.multitenancy.RemoveConnectionUriDomainAPI;
import io.supertokens.webserver.api.multitenancy.RemoveTenantAPI;
import io.supertokens.webserver.api.multitenancy.thirdparty.CreateOrUpdateThirdPartyConfigAPI;
import io.supertokens.webserver.api.multitenancy.thirdparty.RemoveThirdPartyConfigAPI;
import io.supertokens.webserver.api.oauth.CreateUpdateOrGetOAuthClientAPI;
import io.supertokens.webserver.api.oauth.OAuthAcceptAuthConsentRequestAPI;
import io.supertokens.webserver.api.oauth.OAuthAcceptAuthLoginRequestAPI;
import io.supertokens.webserver.api.oauth.OAuthAcceptAuthLogoutRequestAPI;
import io.supertokens.webserver.api.oauth.OAuthAuthAPI;
import io.supertokens.webserver.api.oauth.OAuthClientListAPI;
import io.supertokens.webserver.api.oauth.OAuthGetAuthConsentRequestAPI;
import io.supertokens.webserver.api.oauth.OAuthGetAuthLoginRequestAPI;
import io.supertokens.webserver.api.oauth.OAuthLogoutAPI;
import io.supertokens.webserver.api.oauth.OAuthRejectAuthConsentRequestAPI;
import io.supertokens.webserver.api.oauth.OAuthRejectAuthLoginRequestAPI;
import io.supertokens.webserver.api.oauth.OAuthRejectAuthLogoutRequestAPI;
import io.supertokens.webserver.api.oauth.OAuthTokenAPI;
import io.supertokens.webserver.api.oauth.OAuthTokenIntrospectAPI;
import io.supertokens.webserver.api.oauth.RemoveOAuthClientAPI;
import io.supertokens.webserver.api.oauth.RevokeOAuthSessionAPI;
import io.supertokens.webserver.api.oauth.RevokeOAuthTokenAPI;
import io.supertokens.webserver.api.oauth.RevokeOAuthTokensAPI;
import io.supertokens.webserver.api.passwordless.CheckCodeAPI;
import io.supertokens.webserver.api.passwordless.ConsumeCodeAPI;
import io.supertokens.webserver.api.passwordless.CreateCodeAPI;
import io.supertokens.webserver.api.passwordless.DeleteCodeAPI;
import io.supertokens.webserver.api.passwordless.DeleteCodesAPI;
import io.supertokens.webserver.api.passwordless.GetCodesAPI;
import io.supertokens.webserver.api.saml.CreateOrUpdateSamlClientAPI;
import io.supertokens.webserver.api.saml.CreateSamlLoginRedirectAPI;
import io.supertokens.webserver.api.saml.GetUserInfoAPI;
import io.supertokens.webserver.api.saml.HandleSamlCallbackAPI;
import io.supertokens.webserver.api.saml.LegacyAuthorizeAPI;
import io.supertokens.webserver.api.saml.LegacyCallbackAPI;
import io.supertokens.webserver.api.saml.LegacyTokenAPI;
import io.supertokens.webserver.api.saml.LegacyUserinfoAPI;
import io.supertokens.webserver.api.saml.ListSamlClientsAPI;
import io.supertokens.webserver.api.saml.RemoveSamlClientAPI;
import io.supertokens.webserver.api.saml.SPMetadataAPI;
import io.supertokens.webserver.api.session.HandshakeAPI;
import io.supertokens.webserver.api.session.JWTDataAPI;
import io.supertokens.webserver.api.session.RefreshSessionAPI;
import io.supertokens.webserver.api.session.SessionAPI;
import io.supertokens.webserver.api.session.SessionDataAPI;
import io.supertokens.webserver.api.session.SessionRegenerateAPI;
import io.supertokens.webserver.api.session.SessionRemoveAPI;
import io.supertokens.webserver.api.session.SessionUserAPI;
import io.supertokens.webserver.api.session.VerifySessionAPI;
import io.supertokens.webserver.api.thirdparty.GetUsersByEmailAPI;
import io.supertokens.webserver.api.thirdparty.SignInUpAPI;
import io.supertokens.webserver.api.totp.BulkGetTotpDeviceStatusAPI;
import io.supertokens.webserver.api.totp.CreateOrUpdateTotpDeviceAPI;
import io.supertokens.webserver.api.totp.GetTotpDevicesAPI;
import io.supertokens.webserver.api.totp.ImportTotpDeviceAPI;
import io.supertokens.webserver.api.totp.RemoveTotpDeviceAPI;
import io.supertokens.webserver.api.totp.VerifyTotpAPI;
import io.supertokens.webserver.api.totp.VerifyTotpDeviceAPI;
import io.supertokens.webserver.api.useridmapping.RemoveUserIdMappingAPI;
import io.supertokens.webserver.api.useridmapping.UpdateExternalUserIdInfoAPI;
import io.supertokens.webserver.api.useridmapping.UserIdMappingAPI;
import io.supertokens.webserver.api.usermetadata.BulkGetUserMetadataAPI;
import io.supertokens.webserver.api.usermetadata.RemoveUserMetadataAPI;
import io.supertokens.webserver.api.usermetadata.UserMetadataAPI;
import io.supertokens.webserver.api.userroles.AddUserRoleAPI;
import io.supertokens.webserver.api.userroles.CreateRoleAPI;
import io.supertokens.webserver.api.userroles.GetPermissionsForRoleAPI;
import io.supertokens.webserver.api.userroles.GetRolesAPI;
import io.supertokens.webserver.api.userroles.GetRolesForPermissionAPI;
import io.supertokens.webserver.api.userroles.GetRolesForUserAPI;
import io.supertokens.webserver.api.userroles.GetUsersForRoleAPI;
import io.supertokens.webserver.api.userroles.RemovePermissionsForRoleAPI;
import io.supertokens.webserver.api.userroles.RemoveRoleAPI;
import io.supertokens.webserver.api.userroles.RemoveUserRoleAPI;
import io.supertokens.webserver.api.webauthn.ConsumeRecoverAccountTokenAPI;
import io.supertokens.webserver.api.webauthn.CredentialsRegisterAPI;
import io.supertokens.webserver.api.webauthn.GenerateRecoverAccountTokenAPI;
import io.supertokens.webserver.api.webauthn.GetCredentialAPI;
import io.supertokens.webserver.api.webauthn.GetGeneratedOptionsAPI;
import io.supertokens.webserver.api.webauthn.GetUserFromRecoverAccountTokenAPI;
import io.supertokens.webserver.api.webauthn.ListCredentialsAPI;
import io.supertokens.webserver.api.webauthn.OptionsRegisterAPI;
import io.supertokens.webserver.api.webauthn.RemoveCredentialAPI;
import io.supertokens.webserver.api.webauthn.RemoveOptionsAPI;
import io.supertokens.webserver.api.webauthn.SignInOptionsAPI;
import io.supertokens.webserver.api.webauthn.SignUpWithCredentialRegisterAPI;
import io.supertokens.webserver.api.webauthn.UpdateUserEmailAPI;

public class Webserver extends ResourceDistributor.SingletonResource {

    private static final String RESOURCE_KEY = "io.supertokens.webserver.Webserver";
    private static final Object addLoggingHandlerLock = new Object();
    // we add the random UUI because we want to allow two instances of SuperTokens
    // to run (on different ports) and their tomcat servers should not affect each
    // other.
    private final String TEMP_FOLDER = OperatingSystem.getOS() == OperatingSystem.OS.WINDOWS
            ? "webserver-temp\\" + UUID.randomUUID().toString() + "\\"
            : "webserver-temp/" + UUID.randomUUID().toString() + "/";
    // contextPath is the prefix to all paths for all URLs. So it's "" for us.
    private String CONTEXT_PATH = "";
    private final Main main;
    final PathRouter pathRouter;

    private final WebServerLogging logging;
    private TomcatReference tomcatReference;

    private Webserver(Main main) {
        this.main = main;
        this.logging = new WebServerLogging(main);
        this.pathRouter = new PathRouter(main);
    }

    public static Webserver getInstance(Main main) {
        try {
            return (Webserver) main.getResourceDistributor()
                    .getResource(new TenantIdentifier(null, null, null), RESOURCE_KEY);
        } catch (TenantOrAppNotFoundException e) {
            return (Webserver) main.getResourceDistributor()
                    .setResource(new TenantIdentifier(null, null, null), RESOURCE_KEY, new Webserver(main));
        }
    }

    public void start() {
        if (tomcatReference != null || Thread.currentThread() != main.getMainThread()) {
            return;
        }

        String tempDirLocation = decideTempDirLocation();
        File webserverTemp = new File(tempDirLocation);
        if (!webserverTemp.exists()) {
            webserverTemp.mkdirs();
        }


        CONTEXT_PATH = Config.getBaseConfig(main).getBasePath();

        // this will make it so that if there is a failure, then tomcat will throw an
        // error...
        System.setProperty("org.apache.catalina.startup.EXIT_ON_INIT_FAILURE", "true");

        Tomcat tomcat = new Tomcat();

        setupLogging();

        // baseDir is a place for Tomcat to store temporary files..
        tomcat.setBaseDir(tempDirLocation);

        // set thread pool size and port
        Connector connector = new Connector(new Http11NioProtocol(new H2cEndpoint()));
        connector.setProperty("maxThreads", Config.getBaseConfig(main).getMaxThreadPoolSize() + "");
        connector.setPort(Config.getBaseConfig(main).getPort(main));
        connector.setProperty("address", Config.getBaseConfig(main).getHost(main));

        connector.addUpgradeProtocol(new H2cProtocol(Config.getBaseConfig(main).getMaxThreadPoolSize()));

        tomcat.setConnector(connector);

        // Optionally add a second connector on a separate admin port with its own (small) thread pool, so that
        // liveness/control-plane traffic is isolated from the data-plane pool. Both connectors feed the same
        // context / PathRouter; the PathRouter port gate decides which routes are served on which port. When the
        // admin port is unset the server runs a single connector exactly as before.
        CoreConfig baseConfig = Config.getBaseConfig(main);
        if (baseConfig.isAdminConnectorEnabled()) {
            Connector adminConnector = new Connector(new Http11NioProtocol(new H2cEndpoint()));
            adminConnector.setProperty("maxThreads", baseConfig.getAdminMaxThreadPoolSize() + "");
            adminConnector.setPort(baseConfig.getAdminPort());
            adminConnector.setProperty("address", baseConfig.getHost(main));
            adminConnector.addUpgradeProtocol(new H2cProtocol(baseConfig.getAdminMaxThreadPoolSize()));
            tomcat.getService().addConnector(adminConnector);
        }

        // we do this because we may run multiple tomcat servers in the same JVM
        tomcat.getEngine().setName(main.getProcessId());

        // Harden the default error handling: register our own ErrorReportValve on the host
        // pipeline (Tomcat only auto-adds the default one when the pipeline has none of this
        // class) with the server build string and the exception report turned off, so
        // connector-level / pre-dispatch errors do not disclose the Tomcat version or stack
        // frames to unauthenticated callers.
        ErrorReportValve errorReportValve = new ErrorReportValve();
        errorReportValve.setShowServerInfo(false);
        errorReportValve.setShowReport(false);
        tomcat.getHost().getPipeline().addValve(errorReportValve);

        // create docBase folder and get context
        new File(decideTempDirLocation() + "webapps").mkdirs();
        StandardContext context = (StandardContext) tomcat.addContext(CONTEXT_PATH, "");

        // the amount of time for which we should wait for all requests to finish when
        // calling stop
        context.setUnloadDelay(5000);

        // start tomcat
        try {
            tomcat.start();
        } catch (LifecycleException e) {
            // reusing same port OR not right permissions given.
            Logging.error(main, TenantIdentifier.BASE_TENANT, null, false, e);
            throw new QuitProgramException(
                    "Error while starting webserver. Possible reasons:\n- Another instance of SuperTokens is already "
                            + "running on the same port. If you want to run another instance, please pass a new config "
                            + "file to it with a different port or specify the port via CLI options. \n- If you are "
                            + "running this on port 80 or 443, make "
                            + "sure to give the right permission to SuperTokens.\n- The provided host is not available"
                            + " on this server");
        }

        tomcatReference = new TomcatReference(tomcat, context);

        setupRoutes();
    }

    // Cleartext HTTP/2 (h2c) next to HTTP/1.1 on a connector: prior-knowledge HTTP/2 and the HTTP/1.1 Upgrade
    // handshake.
    private static class H2cProtocol extends Http2Protocol {
        H2cProtocol(int maxThreads) {
            // Tomcat's defaults execute 20 streams per connection and queue the rest inside the connection, however
            // many pool threads are free. Let a connection use the whole stream pool (see H2cEndpoint), which has as
            // many threads as the connector's pool, and advertise no more streams than that.
            setMaxConcurrentStreams(maxThreads);
            setMaxConcurrentStreamExecution(maxThreads);
        }

        @Override
        public boolean accept(org.apache.coyote.Request request) {
            // To upgrade a request, Tomcat buffers its body in memory up to the connector's maxSavePostSize (4 KB)
            // and answers 413 above it. Requests with a body are served over HTTP/1.1 instead; clients such as the
            // default java.net.http.HttpClient offer the upgrade on the first request of every connection.
            if (request.getHeader("transfer-encoding") != null) {
                return false;
            }
            try {
                if (request.getContentLengthLong() > 0) {
                    return false;
                }
            } catch (IllegalArgumentException e) {
                // A repeated or non-numeric Content-Length. Tomcat calls accept() before it validates the headers,
                // so leave the request to HTTP/1.1, which answers 400.
                return false;
            }
            return super.accept(request);
        }
    }

    // Set on the threads of the HTTP/2 stream pools (see H2cEndpoint).
    private static final ThreadLocal<Boolean> ON_HTTP2_STREAM_POOL = new ThreadLocal<>();

    // Whether the calling thread is one of an HTTP/2 stream pool rather than of a connector's own pool, so that pool
    // saturation can be measured per pool.
    public static boolean isOnHttp2StreamPool() {
        return Boolean.TRUE.equals(ON_HTTP2_STREAM_POOL.get());
    }

    // A connector endpoint that runs HTTP/2 streams on a pool of their own. Tomcat hands each HTTP/2 stream to the
    // connector's executor as soon as its headers arrive, and reads the connection's later frames, request bodies
    // included, with another task on that same executor. If every pool thread holds a stream waiting for its body,
    // the read that would deliver the bodies never runs, and the streams fail after Tomcat's stream read timeout
    // (20 s), with HTTP/1.1 requests stuck behind them. On their own pool, as large as the connector's, streams can
    // no longer take the threads that HTTP/1.1 requests and HTTP/2 connection reads run on. HTTP/1.1 and HTTP/2
    // requests together can so run on up to twice the configured pool size.
    private static class H2cEndpoint extends NioEndpoint {
        // Tomcat's (package-private) task class for running an HTTP/2 stream.
        private static final String STREAM_TASK_CLASS = "org.apache.coyote.http2.StreamRunnable";

        private final Executor routingExecutor = this::execute;
        private volatile ThreadPoolExecutor streamExecutor = null;

        @Override
        public void createExecutor() {
            super.createExecutor();
            // Same settings as the connector's own pool, except that its threads are only started when needed, so a
            // server without HTTP/2 clients keeps no extra idle threads.
            TaskQueue queue = new TaskQueue(getMaxQueueSize());
            TaskThreadFactory threadFactory = new TaskThreadFactory(getName() + "-h2-exec-", getDaemon(),
                    getThreadPriority());
            streamExecutor = new ThreadPoolExecutor(0, getMaxThreads(), getThreadsMaxIdleTime(),
                    TimeUnit.MILLISECONDS, queue, worker -> threadFactory.newThread(() -> {
                        ON_HTTP2_STREAM_POOL.set(Boolean.TRUE);
                        worker.run();
                    }));
            queue.setParent(streamExecutor);
        }

        @Override
        public void shutdownExecutor() {
            super.shutdownExecutor();
            ThreadPoolExecutor streams = streamExecutor;
            if (streams != null) {
                streamExecutor = null;
                streams.shutdownNow();
                long timeout = getExecutorTerminationTimeoutMillis();
                if (timeout > 0) {
                    try {
                        streams.awaitTermination(timeout, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                ((TaskQueue) streams.getQueue()).setParent(null);
            }
        }

        @Override
        public Executor getExecutor() {
            return super.getExecutor() == null ? null : routingExecutor;
        }

        private void execute(Runnable task) {
            ThreadPoolExecutor streams = streamExecutor;
            if (streams != null && STREAM_TASK_CLASS.equals(task.getClass().getName())) {
                streams.execute(task);
                return;
            }
            Executor connectorExecutor = super.getExecutor();
            if (connectorExecutor == null) {
                throw new RejectedExecutionException();
            }
            connectorExecutor.execute(task);
        }
    }

    private String decideTempDirLocation(){
        String userSetTempDir = CLIOptions.get(main).getTempDirLocation();
        if(userSetTempDir != null && !userSetTempDir.endsWith(File.separator)) {
            userSetTempDir = userSetTempDir + File.separator;
        }
        String defaultTempDir = CLIOptions.get(main).getInstallationPath() + TEMP_FOLDER;
        return userSetTempDir != null ? userSetTempDir : defaultTempDir;
    }

    private void setupRoutes() {
        addAPI(new NotFoundOrHelloAPI(main));
        addAPI(new HelloAPI(main));
        addAPI(new LivezAPI(main));
        addAPI(new JWKSPublicAPI(main));
        addAPI(new SessionAPI(main));
        addAPI(new VerifySessionAPI(main));
        addAPI(new RefreshSessionAPI(main));
        addAPI(new SessionUserAPI(main));
        addAPI(new SessionDataAPI(main));
        addAPI(new ConfigAPI(main));
        addAPI(new HandshakeAPI(main));
        addAPI(new SessionRemoveAPI(main));
        addAPI(new ApiVersionAPI(main));
        addAPI(new SessionRegenerateAPI(main));
        addAPI(new JWTDataAPI(main));
        addAPI(new SignUpAPI(main));
        addAPI(new SignInAPI(main));
        addAPI(new GeneratePasswordResetTokenAPI(main));
        addAPI(new ResetPasswordAPI(main));
        addAPI(new RecipeRouter(main, new UserAPI(main), new io.supertokens.webserver.api.thirdparty.UserAPI(main),
                new io.supertokens.webserver.api.passwordless.UserAPI(main)));
        addAPI(new GenerateEmailVerificationTokenAPI(main));
        addAPI(new VerifyEmailAPI(main));
        addAPI(new GetUsersByEmailAPI(main));
        addAPI(new SignInUpAPI(main));
        addAPI(new GetCodesAPI(main));
        addAPI(new DeleteCodesAPI(main));
        addAPI(new DeleteCodeAPI(main));
        addAPI(new CreateCodeAPI(main));
        addAPI(new CheckCodeAPI(main));
        addAPI(new ConsumeCodeAPI(main));
        addAPI(new TelemetryAPI(main));
        addAPI(new UsersCountAPI(main));
        addAPI(new ActiveUsersCountAPI(main));
        addAPI(new UsersAPI(main));
        addAPI(new DeleteUserAPI(main));
        addAPI(new RevokeAllTokensForUserAPI(main));
        addAPI(new UnverifyEmailAPI(main));
        addAPI(new JWTSigningAPI(main));
        addAPI(new JWKSAPI(main));
        addAPI(new UserMetadataAPI(main));
        addAPI(new RemoveUserMetadataAPI(main));
        addAPI(new BulkGetUserMetadataAPI(main));
        addAPI(new CreateRoleAPI(main));
        addAPI(new AddUserRoleAPI(main));
        addAPI(new RemoveUserRoleAPI(main));
        addAPI(new GetRolesForUserAPI(main));
        addAPI(new GetUsersForRoleAPI(main));
        addAPI(new GetPermissionsForRoleAPI(main));
        addAPI(new RemovePermissionsForRoleAPI(main));
        addAPI(new GetRolesForPermissionAPI(main));
        addAPI(new RemoveRoleAPI(main));
        addAPI(new GetRolesAPI(main));
        addAPI(new UserIdMappingAPI(main));
        addAPI(new RemoveUserIdMappingAPI(main));
        addAPI(new CreateOrUpdateTotpDeviceAPI(main));
        addAPI(new VerifyTotpDeviceAPI(main));
        addAPI(new VerifyTotpAPI(main));
        addAPI(new RemoveTotpDeviceAPI(main));
        addAPI(new GetTotpDevicesAPI(main));
        addAPI(new ImportTotpDeviceAPI(main));
        addAPI(new BulkGetTotpDeviceStatusAPI(main));
        addAPI(new UpdateExternalUserIdInfoAPI(main));
        addAPI(new ImportUserWithPasswordHashAPI(main));
        addAPI(new LicenseKeyAPI(main));
        addAPI(new EEFeatureFlagAPI(main));
        addAPI(new DashboardUserAPI(main));
        addAPI(new VerifyDashboardUserSessionAPI(main));
        addAPI(new DashboardSignInAPI(main));
        addAPI(new RevokeSessionAPI(main));
        addAPI(new GetDashboardUsersAPI(main));
        addAPI(new GetDashboardSessionsForUserAPI(main));
        addAPI(new SearchTagsAPI(main));

        addAPI(new CreateOrUpdateConnectionUriDomainAPI(main)); // deprecated
        addAPI(new CreateOrUpdateConnectionUriDomainV2API(main));
        addAPI(new RemoveConnectionUriDomainAPI(main));
        addAPI(new ListConnectionUriDomainsAPI(main)); // deprecated
        addAPI(new ListConnectionUriDomainsV2API(main));

        addAPI(new CreateOrUpdateAppAPI(main)); // deprecated
        addAPI(new CreateOrUpdateAppV2API(main));
        addAPI(new RemoveAppAPI(main));
        addAPI(new ListAppsAPI(main)); // deprecated
        addAPI(new ListAppsV2API(main));

        addAPI(new CreateOrUpdateTenantOrGetTenantAPI(main)); // deprecated
        addAPI(new CreateOrUpdateTenantOrGetTenantV2API(main));
        addAPI(new RemoveTenantAPI(main));
        addAPI(new ListTenantsAPI(main)); // deprecated
        addAPI(new ListTenantsV2API(main));

        addAPI(new CreateOrUpdateThirdPartyConfigAPI(main));
        addAPI(new RemoveThirdPartyConfigAPI(main));

        addAPI(new AssociateUserToTenantAPI(main));
        addAPI(new DisassociateUserFromTenant(main));

        addAPI(new GetUserByIdAPI(main));
        addAPI(new ListUsersByAccountInfoAPI(main));

        addAPI(new CanCreatePrimaryUserAPI(main));
        addAPI(new CreatePrimaryUserAPI(main));
        addAPI(new CanLinkAccountsAPI(main));
        addAPI(new LinkAccountsAPI(main));
        addAPI(new UnlinkAccountAPI(main));
        addAPI(new ConsumeResetPasswordAPI(main));

        addAPI(new RequestStatsAPI(main));
        addAPI(new GlobalRequestStatsAPI(main));
        addAPI(new GetTenantCoreConfigForDashboardAPI(main));

        addAPI(new BulkImportAPI(main));
        addAPI(new DeleteBulkImportUserAPI(main));
        addAPI(new ImportUserAPI(main));
        addAPI(new CountBulkImportUsersAPI(main));

        addAPI(new OAuthAuthAPI(main));
        addAPI(new OAuthTokenAPI(main));
        addAPI(new CreateUpdateOrGetOAuthClientAPI(main));
        addAPI(new OAuthClientListAPI(main));
        addAPI(new RemoveOAuthClientAPI(main));

        addAPI(new OAuthGetAuthConsentRequestAPI(main));
        addAPI(new OAuthAcceptAuthConsentRequestAPI(main));
        addAPI(new OAuthRejectAuthConsentRequestAPI(main));
        addAPI(new OAuthGetAuthLoginRequestAPI(main));
        addAPI(new OAuthAcceptAuthLoginRequestAPI(main));
        addAPI(new OAuthRejectAuthLoginRequestAPI(main));
        addAPI(new OAuthAcceptAuthLogoutRequestAPI(main));
        addAPI(new OAuthRejectAuthLogoutRequestAPI(main));
        addAPI(new OAuthTokenIntrospectAPI(main));

        addAPI(new RevokeOAuthTokenAPI(main));
        addAPI(new RevokeOAuthTokensAPI(main));
        addAPI(new RevokeOAuthSessionAPI(main));
        addAPI(new OAuthLogoutAPI(main));

        // saml
        addAPI(new CreateOrUpdateSamlClientAPI(main));
        addAPI(new ListSamlClientsAPI(main));
        addAPI(new RemoveSamlClientAPI(main));
        addAPI(new CreateSamlLoginRedirectAPI(main));
        addAPI(new HandleSamlCallbackAPI(main));
        addAPI(new GetUserInfoAPI(main));
        addAPI(new LegacyAuthorizeAPI(main));
        addAPI(new LegacyCallbackAPI(main));
        addAPI(new LegacyTokenAPI(main));
        addAPI(new LegacyUserinfoAPI(main));
        addAPI(new SPMetadataAPI(main));

        //webauthn
        addAPI(new OptionsRegisterAPI(main));
        addAPI(new SignInOptionsAPI(main));
        addAPI(new CredentialsRegisterAPI(main));
        addAPI(new SignUpWithCredentialRegisterAPI(main));
        addAPI(new GetGeneratedOptionsAPI(main));
        addAPI(new io.supertokens.webserver.api.webauthn.SignInAPI(main));
        addAPI(new ConsumeRecoverAccountTokenAPI(main));
        addAPI(new GenerateRecoverAccountTokenAPI(main));
        addAPI(new GetUserFromRecoverAccountTokenAPI(main));
        addAPI(new RemoveCredentialAPI(main));
        addAPI(new RemoveOptionsAPI(main));
        addAPI(new ListCredentialsAPI(main));
        addAPI(new GetCredentialAPI(main));
        addAPI(new UpdateUserEmailAPI(main));

        addAPI(new MigrationModeAPI(main));
        addAPI(new MigrationBackfillProgressAPI(main));

        // All routes are registered now, so validate that every configured route-scope override path
        // (admin_only_paths / admin_preferred_paths) matches a known API — fail startup on a typo.
        pathRouter.validateRouteScopeOverrides();

        StandardContext context = tomcatReference.getContext();
        Tomcat tomcat = tomcatReference.getTomcat();

        tomcat.addServlet(CONTEXT_PATH, pathRouter.getPath(), pathRouter);
        context.addServletMappingDecoded(pathRouter.getPath(), pathRouter.getPath());
    }

    public void addAPI(WebserverAPI api) {
        this.pathRouter.addAPI(api);
    }

    public void stop() {
        if (tomcatReference != null && Thread.currentThread() == main.getMainThread()) {
            Tomcat tomcat = tomcatReference.getTomcat();
            if (tomcat.getServer() == null) {
                return;
            }
            Logging.info(main, TenantIdentifier.BASE_TENANT, "Stopping webserver...", true);
            if (tomcat.getServer().getState() != LifecycleState.DESTROYED) {
                if (tomcat.getServer().getState() != LifecycleState.STOPPED) {
                    try {
                        // this stops all new requests and waits for all requests to finish. The wait
                        // amount is defined by unloadDelay
                        tomcat.stop();
                    } catch (LifecycleException e) {
                        Logging.error(main, TenantIdentifier.BASE_TENANT, "Stop tomcat error.", false, e);
                    }
                }
                try {
                    tomcat.destroy();
                } catch (LifecycleException e) {
                    Logging.error(main, TenantIdentifier.BASE_TENANT, "Destroy tomcat error.", false, e);
                }
            }
        }

        // delete BASEDIR folder created by tomcat
        try {
            // we want to clear just this process' folder and not all since other processes
            // might still be running.
            FileUtils.deleteDirectory(new File(decideTempDirLocation()));
        } catch (Exception ignored) {
        }

        tomcatReference = null;
    }

    private void setupLogging() {

        /*
         * NOTE: The log this produces is only accurate in production or development.
         *
         * For testing, it may happen that multiple processes are running at the same
         * time which can lead to one of them being the winner and its main instance
         * being attached to logger class. This would yield inaccurate processIds during
         * logging.
         *
         * Finally, during testing, the winner's logger might be removed, in which case
         * nothing will be handling logging and tomcat's logs would not be outputed
         * anywhere.
         *
         */

        synchronized (addLoggingHandlerLock) {
            Logger logger = Logger.getLogger("org.apache");
            if (logger.getHandlers().length > 0) {
                // a handler already exists, so we don't need to add one again.
                return;
            }

            Handler[] parentHandler = logger.getParent().getHandlers();
            for (Handler handler : parentHandler) {
                logger.getParent().removeHandler(handler);
            }
            logger.setUseParentHandlers(false);
            logger.addHandler(this.logging);
        }
    }

    public void closeLogger() {
        synchronized (addLoggingHandlerLock) {
            Logger logger = Logger.getLogger("org.apache");
            logger.removeHandler(this.logging);
        }
    }

    @TestOnly
    public TomcatReference getTomcatReference(){
        return tomcatReference;
    }

    public static class TomcatReference {
        private Tomcat tomcat;
        private StandardContext context;

        TomcatReference(Tomcat tomcat, StandardContext context) {
            this.tomcat = tomcat;
            this.context = context;
        }

        Tomcat getTomcat() {
            return tomcat;
        }

        @TestOnly
        public Tomcat getTomcatForTest(){
            return tomcat;
        }

        StandardContext getContext() {
            return context;
        }
    }
}
