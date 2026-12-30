package io.hyperfoil.deploy.ssh;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.apache.sshd.scp.server.ScpCommandFactory;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.auth.password.AcceptAllPasswordAuthenticator;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class FileTransferTest {

   @TempDir
   Path tempDir;

   private SshServer server;
   private SshClient client;
   private ClientSession session;

   @BeforeEach
   void startSshServer() throws Exception {
      server = SshServer.setUpDefaultServer();
      server.setHost("127.0.0.1");
      server.setPort(0);
      server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider());
      server.setPasswordAuthenticator(AcceptAllPasswordAuthenticator.INSTANCE);
      server.setCommandFactory(new ScpCommandFactory());
      server.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
      server.start();

      client = SshClient.setUpDefaultClient();
      client.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
      client.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
      client.start();
      session = client.connect("user", "127.0.0.1", server.getPort())
            .verify(TimeUnit.SECONDS.toMillis(10)).getSession();
      session.addPasswordIdentity("password");
      session.auth().verify(TimeUnit.SECONDS.toMillis(10));
   }

   @AfterEach
   void stopSshServer() throws Exception {
      if (session != null) {
         session.close();
      }
      if (client != null) {
         client.stop();
      }
      if (server != null) {
         server.stop(true);
      }
   }

   @Test
   public void testScpUpload() throws Exception {
      testUpload(FileTransfer.PROTOCOL_SCP);
   }

   @Test
   public void testSftpUpload() throws Exception {
      testUpload(FileTransfer.PROTOCOL_SFTP);
   }

   private void testUpload(String protocol) throws Exception {
      Path localFile = Files.writeString(tempDir.resolve(protocol + ".txt"), protocol);
      Path remoteDir = Files.createDirectory(tempDir.resolve(protocol + "-remote"));
      try (FileTransfer transfer = new FileTransfer(session, protocol)) {
         transfer.upload(localFile.toString(), remoteDir.resolve("single.txt").toString());
         transfer.upload(List.of(localFile.toString()), remoteDir.toString());
      }
      assertEquals(protocol, Files.readString(remoteDir.resolve("single.txt")));
      assertEquals(protocol, Files.readString(remoteDir.resolve(localFile.getFileName())));
   }
}
