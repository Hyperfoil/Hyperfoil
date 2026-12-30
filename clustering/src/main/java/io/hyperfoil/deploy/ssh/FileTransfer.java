package io.hyperfoil.deploy.ssh;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.scp.client.ScpClient;
import org.apache.sshd.scp.client.ScpClientCreator;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;

public class FileTransfer implements AutoCloseable {

   public static final String PROTOCOL_SCP = "scp";
   /** SFTP support is experimental. */
   public static final String PROTOCOL_SFTP = "sftp";

   private static final Logger log = LogManager.getLogger(FileTransfer.class);

   private final FileTransferClient client;

   /**
    * Uses the given protocol ({@link #PROTOCOL_SCP} or {@link #PROTOCOL_SFTP}).
    */
   FileTransfer(ClientSession session, String fileTransferClient) throws IOException {
      log.info("Using {} protocol for file transfer", fileTransferClient);
      if (PROTOCOL_SCP.equals(fileTransferClient)) {
         this.client = new Scp(session);
      } else if (PROTOCOL_SFTP.equals(fileTransferClient)) {
         this.client = new Sftp(session);
      } else {
         throw new IllegalArgumentException("Invalid file transfer client '" + fileTransferClient + "', expected '"
               + PROTOCOL_SCP + "' or '" + PROTOCOL_SFTP + "'");
      }
   }

   /**
    * Uploads one file to the exact remote path.
    */
   public void upload(String localFile, String remoteFile) throws IOException {
      this.client.upload(localFile, remoteFile);
   }

   /**
    * Uploads files to an existing remote directory.
    */
   public void upload(List<String> localFiles, String remoteDirectory) throws IOException {
      this.client.upload(localFiles, remoteDirectory);
   }

   @Override
   public void close() throws IOException {
      this.client.close();
   }

   private interface FileTransferClient {
      void upload(String localFile, String remoteFile) throws IOException;

      void upload(List<String> localFiles, String remoteDirectory) throws IOException;

      void close() throws IOException;
   }

   private static class Scp implements FileTransferClient {

      private final ScpClient scpClient;

      Scp(ClientSession session) {
         this.scpClient = ScpClientCreator.instance().createScpClient(session);
      }

      @Override
      public void upload(String localFile, String remoteFile) throws IOException {
         this.scpClient.upload(localFile, remoteFile, ScpClient.Option.PreserveAttributes);
      }

      @Override
      public void upload(List<String> localFiles, String remoteDirectory) throws IOException {
         if (!localFiles.isEmpty()) {
            String remote = remoteDirectory.endsWith("/") ? remoteDirectory : remoteDirectory + "/";
            this.scpClient.upload(localFiles.toArray(String[]::new), remote, ScpClient.Option.PreserveAttributes);
         }
      }

      @Override
      public void close() {
      }
   }

   private static class Sftp implements FileTransferClient {

      private final SftpClient sftpClient;

      Sftp(ClientSession session) throws IOException {
         this.sftpClient = SftpClientFactory.instance().createSftpClient(session);
      }

      @Override
      public void upload(String localFile, String remoteFile) throws IOException {
         try (InputStream in = new FileInputStream(localFile);
               OutputStream out = sftpClient.write(remoteFile, SftpClient.OpenMode.Write,
                     SftpClient.OpenMode.Create, SftpClient.OpenMode.Truncate)) {
            in.transferTo(out);
         }
      }

      @Override
      public void upload(List<String> localFiles, String remoteDirectory) throws IOException {
         String remote = remoteDirectory.endsWith("/") ? remoteDirectory : remoteDirectory + "/";
         for (String localFile : localFiles) {
            upload(localFile, remote + new File(localFile).getName());
         }
      }

      @Override
      public void close() throws IOException {
         this.sftpClient.close();
      }
   }
}
