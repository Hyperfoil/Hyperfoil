package io.hyperfoil.deploy.ssh;

import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.future.AuthFuture;
import org.apache.sshd.client.future.ConnectFuture;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.util.GenericUtils;
import org.apache.sshd.common.util.io.resource.URLResource;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.core.CoreModuleProperties;
import org.kohsuke.MetaInfServices;

import io.hyperfoil.api.config.Agent;
import io.hyperfoil.api.config.Benchmark;
import io.hyperfoil.api.config.BenchmarkDefinitionException;
import io.hyperfoil.api.deployment.DeployedAgent;
import io.hyperfoil.api.deployment.Deployer;
import io.hyperfoil.api.deployment.DeploymentException;
import io.hyperfoil.internal.Controller;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Handler;

public class SshDeployer implements Deployer {
   private static final Logger log = LogManager.getLogger(SshDeployer.class);
   static final long TIMEOUT = 10000;

   private final SshClient client;

   protected SshDeployer() {
      client = SshClient.setUpDefaultClient();

      // Session never closed for being idle. Controller sessions stay open during the whole run
      // SFTP read: sshd sees zero, uses its own default = 10 minutes per read. Not infinite, still has a limit.
      CoreModuleProperties.IDLE_TIMEOUT.set(client, Duration.ZERO);
      // Socket read has no timeout = waits forever.
      // This is also the sshd default value for this property.
      CoreModuleProperties.NIO2_READ_TIMEOUT.set(client, Duration.ZERO);
      // NIO Workers setup
      CoreModuleProperties.NIO_WORKERS.set(client, 1);

      client.start();
      client.setServerKeyVerifier((clientSession1, remoteAddress, serverKey) -> true);
   }

   @Override
   public DeployedAgent start(Agent agent, String runId, Benchmark benchmark, Consumer<Throwable> exceptionHandler) {
      String hostname = null, username = null;
      // null means 'not configured': we'll try the well-known default key names
      String sshKey = null;
      int port = -1;
      String dir = null, extras = null, cpu = null;
      if (agent.inlineConfig != null) {
         URL url;
         try {
            // the scheme will be later ignored
            url = new URL("http://" + agent.inlineConfig);
         } catch (MalformedURLException e) {
            throw new BenchmarkDefinitionException("Failed to parse host:port", e);
         }
         hostname = url.getHost();
         port = url.getPort();
         username = url.getUserInfo();
      }
      if (agent.properties != null) {
         hostname = agent.properties.getOrDefault("host", hostname);
         username = agent.properties.getOrDefault("user", username);
         sshKey = agent.properties.getOrDefault("sshKey", sshKey);
         String portString = agent.properties.get("port");
         if (portString != null) {
            try {
               port = Integer.parseInt(portString);
            } catch (NumberFormatException e) {
               log.error("Failed to parse port number for {}: {}", agent.name, portString);
            }
         }
         dir = agent.properties.get("dir");
         extras = agent.properties.get("extras");
         cpu = agent.properties.get("cpu");
      }
      if (hostname == null) {
         hostname = agent.name;
      }
      if (port < 0) {
         port = 22;
      }
      if (username == null) {
         username = System.getProperty("user.name");
      }
      if (dir == null) {
         dir = Controller.ROOT_DIR.toString();
      }
      try {
         SshDeployedAgent deployedAgent = createAgent(agent.name, runId, username, hostname, sshKey, port, dir, extras, cpu);
         ClientSession session = connectAndLogin(sshKey, username, hostname, port);
         deployedAgent.deploy(session, exceptionHandler);
         return deployedAgent;
      } catch (IOException | GeneralSecurityException e) {
         exceptionHandler.accept(new DeploymentException(
               "Cannot connect to agent " + agent.name + " at " + username + "@" + hostname + ":" + port, e));
         return null;
      } catch (DeploymentException e) {
         exceptionHandler.accept(e);
         return null;
      }
   }

   protected SshDeployedAgent createAgent(String name, String runId, String username, String hostname, String sshKey,
         int port, String dir, String extras, String cpu) {
      return new SshDeployedAgent(name, runId, username, hostname, sshKey, port, dir, extras, cpu);
   }

   @Override
   public boolean hasControllerLog() {
      return false;
   }

   @Override
   public void downloadControllerLog(long offset, long maxLength, String destinationFile, Handler<AsyncResult<Void>> handler) {
      throw new UnsupportedOperationException();
   }

   @Override
   public void downloadAgentLog(DeployedAgent deployedAgent, long offset, long maxLength, String destinationFile,
         Handler<AsyncResult<Void>> handler) {
      SshDeployedAgent sshAgent = (SshDeployedAgent) deployedAgent;
      try {
         ClientSession session = connectAndLogin(sshAgent.sshKey, sshAgent.username, sshAgent.hostname, sshAgent.port);
         sshAgent.downloadLog(session, offset, maxLength, destinationFile, handler);
      } catch (IOException | DeploymentException | GeneralSecurityException e) {
         handler.handle(Future.failedFuture(e));
      }
   }

   /**
    * Finds the private key to authenticate with. When the agent does not set the <code>sshKey</code> property we try the
    * well-known default key names in order; otherwise the configured key must exist.
    */
   private Path resolveKeyFile(String sshKey) throws DeploymentException {
      Path sshDir = Paths.get(System.getProperty("user.home"), ".ssh");
      if (sshKey != null) {
         Path keyFile = sshDir.resolve(sshKey);
         if (!Files.isReadable(keyFile)) {
            throw new DeploymentException("SSH key file " + keyFile
                  + " does not exist or is not readable; check the 'sshKey' property of the agent.", null);
         }
         return keyFile;
      }
      // tried in this order when the agent does not set the 'sshKey' property
      List<String> defaultKeys = List.of("id_rsa", "id_ed25519", "id_ecdsa");
      for (String candidate : defaultKeys) {
         Path keyFile = sshDir.resolve(candidate);
         if (Files.isReadable(keyFile)) {
            return keyFile;
         }
      }
      throw new DeploymentException("Cannot find any SSH key in " + sshDir + " (tried "
            + String.join(", ", defaultKeys) + "); set the 'sshKey' property of the agent to the name of a key file "
            + "in that directory.", null);
   }

   private ClientSession connectAndLogin(String sshKey, String username, String hostname, int port)
         throws IOException, GeneralSecurityException, DeploymentException {
      Path keyFile = resolveKeyFile(sshKey);

      ConnectFuture connect = client.connect(username, hostname, port).verify(15000);
      ClientSession session = connect.getSession();

      URLResource identity = new URLResource(keyFile.toUri().toURL());

      try (InputStream inputStream = identity.openInputStream()) {
         session.addPublicKeyIdentity(GenericUtils.head(SecurityUtils.loadKeyPairIdentities(
               session,
               identity,
               inputStream,
               (s, resourceKey, retryIndex) -> null)));
      }

      AuthFuture auth = session.auth();
      if (!auth.await(TIMEOUT)) {
         throw new DeploymentException("Not authenticated within timeout", null);
      }
      if (!auth.isSuccess()) {
         throw new DeploymentException("Failed to authenticate", auth.getException());
      }
      return session;
   }

   @Override
   public void close() {
      client.stop();
   }

   @MetaInfServices(Deployer.Factory.class)
   public static class Factory implements Deployer.Factory {
      @Override
      public String name() {
         return "ssh";
      }

      @Override
      public SshDeployer create() {
         return new SshDeployer();
      }
   }
}
