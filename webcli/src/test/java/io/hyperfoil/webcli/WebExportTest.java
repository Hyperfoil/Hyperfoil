package io.hyperfoil.webcli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.aesh.command.CommandException;
import org.aesh.command.CommandResult;
import org.junit.jupiter.api.Test;

import io.hyperfoil.cli.context.HyperfoilCliContext;
import io.hyperfoil.cli.context.HyperfoilCommandInvocation;
import io.hyperfoil.client.RestClient;
import io.hyperfoil.controller.Client;

public class WebExportTest {

   @Test
   public void unknownFormatFailsLikeTheCliExport() {
      WebExport export = newExport("XML");
      List<String> printed = new ArrayList<>();
      HyperfoilCommandInvocation invocation = mockInvocation(mockConnectedContext(), printed);

      CommandException e = assertThrows(CommandException.class, () -> export.execute(invocation));

      assertEquals("Unknown format 'XML', please use JSON or CSV", e.getMessage());
      // The command must fail before it prints anything.
      assertTrue(printed.isEmpty());
   }

   @Test
   public void jsonExportSuggestsJsonFilename() throws Exception {
      WebExport export = newExport("JSON");
      List<String> printed = new ArrayList<>();
      HyperfoilCommandInvocation invocation = mockInvocation(mockConnectedContext(), printed);

      assertEquals(CommandResult.SUCCESS, export.execute(invocation));

      assertEquals(2, printed.size());
      assertEquals("__HYPERFOIL_DOWNLOAD_MAGIC__ /run/00042/stats/all/json 00042.json", printed.get(1));
   }

   @Test
   public void csvExportSuggestsZipFilename() throws Exception {
      // Lowercase input: locks the URL (toLowerCase) and filename (toUpperCase) together.
      WebExport export = newExport("csv");
      List<String> printed = new ArrayList<>();
      HyperfoilCommandInvocation invocation = mockInvocation(mockConnectedContext(), printed);

      assertEquals(CommandResult.SUCCESS, export.execute(invocation));

      assertEquals(2, printed.size());
      // CSV export is a zip archive, the suggested filename must say so.
      assertEquals("__HYPERFOIL_DOWNLOAD_MAGIC__ /run/00042/stats/all/csv 00042.zip", printed.get(1));
   }

   @Test
   public void staleServerRunDoesNotSkipConnectionCheck() {
      // client() is null on the mock (disconnected), but the context still holds a run.
      // The override replaces the real ensureConnection, which would connect to localhost:8090.
      WebExport export = new WebExport() {
         @Override
         protected void ensureConnection(HyperfoilCommandInvocation invocation) throws CommandException {
            throw new CommandException("Not connected");
         }
      };
      export.format = "JSON";
      HyperfoilCliContext ctx = mock(HyperfoilCliContext.class);
      when(ctx.serverRun()).thenReturn(mock(Client.RunRef.class));
      List<String> printed = new ArrayList<>();
      HyperfoilCommandInvocation invocation = mockInvocation(ctx, printed);

      CommandException e = assertThrows(CommandException.class, () -> export.execute(invocation));

      assertEquals("Not connected", e.getMessage());
      assertTrue(printed.isEmpty());
   }

   private WebExport newExport(String format) {
      WebExport export = new WebExport();
      export.format = format;
      return export;
   }

   private HyperfoilCommandInvocation mockInvocation(HyperfoilCliContext ctx, List<String> printed) {
      HyperfoilCommandInvocation invocation = mock(HyperfoilCommandInvocation.class);
      when(invocation.context()).thenReturn(ctx);
      // println comes in two overloads; record both so the test does not depend on
      // which one the command calls.
      doAnswer(inv -> {
         printed.add(inv.getArgument(0));
         return null;
      }).when(invocation).println(anyString());
      doAnswer(inv -> {
         printed.add(inv.getArgument(0));
         return null;
      }).when(invocation).println(anyString(), anyBoolean());
      return invocation;
   }

   private HyperfoilCliContext mockConnectedContext() {
      Client.RunRef runRef = mock(Client.RunRef.class);
      when(runRef.id()).thenReturn("00042");
      HyperfoilCliContext ctx = mock(HyperfoilCliContext.class);
      when(ctx.client()).thenReturn(mock(RestClient.class));
      when(ctx.serverRun()).thenReturn(runRef);
      return ctx;
   }
}
