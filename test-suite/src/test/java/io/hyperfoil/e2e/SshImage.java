package io.hyperfoil.e2e;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;

import org.testcontainers.images.builder.ImageFromDockerfile;

/** The JDK image with an SSH server, used for the controller and agent containers. */
final class SshImage {
   private static final ImageFromDockerfile IMAGE = new ImageFromDockerfile(imageName(), false)
         .withFileFromPath("Dockerfile", dockerfile());

   private SshImage() {
   }

   static ImageFromDockerfile get() {
      return IMAGE;
   }

   private static String imageName() {
      try {
         byte[] digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(dockerfile()));
         return "hyperfoil-e2e-sshd-" + java.util.HexFormat.of().formatHex(digest).substring(0, 12);
      } catch (Exception e) {
         throw new AssertionError("Cannot hash the test Dockerfile", e);
      }
   }

   private static Path dockerfile() {
      try {
         return Path.of(SshImage.class.getResource("/e2e/Dockerfile").toURI());
      } catch (Exception e) {
         throw new AssertionError("Cannot find the test Dockerfile", e);
      }
   }
}