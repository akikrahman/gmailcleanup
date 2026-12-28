import com.google.api.client.auth.oauth2.Credential;
import com.google.api.client.extensions.java6.auth.oauth2.AuthorizationCodeInstalledApp;
import com.google.api.client.extensions.jetty.auth.oauth2.LocalServerReceiver;
import com.google.api.client.googleapis.auth.oauth2.GoogleAuthorizationCodeFlow;
import com.google.api.client.googleapis.auth.oauth2.GoogleClientSecrets;
import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.http.javanet.NetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.client.util.store.FileDataStoreFactory;
import com.google.api.services.gmail.Gmail;
import com.google.api.services.gmail.GmailScopes;
import com.google.api.services.gmail.model.Message;
import com.google.api.services.gmail.model.MessagePartHeader;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Scanner;
import java.util.Set;
import java.util.ArrayList;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public class Main {
    private static final String APPLICATION_NAME = "Gmail Cleanup";
    private static final GsonFactory JSON = GsonFactory.getDefaultInstance();
    private static final Path CREDENTIALS = Path.of("credentials.json");
    // Use a fresh token store so an earlier read-only authorization cannot be reused.
    private static final Path TOKENS = Path.of("tokens-modify");
    private static final String OLLAMA_MODEL = System.getProperty("ollama.model", "gemma3:12b");
    private static final Duration OLLAMA_TIMEOUT = Duration.ofMinutes(5);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).build();

    public static void main(String[] args) throws Exception {
        Gmail gmail = gmailService();
        Scanner input = new Scanner(System.in);
        System.out.println("Search Gmail with a Gmail query (examples: from:someone@example.com, older_than:1y, is:unread).");
        System.out.print("Query: ");
        String query = input.nextLine().trim();
        if (query.isEmpty()) {
            System.out.println("A search query is required.");
            return;
        }

        List<Message> messages = gmail.users().messages().list("me").setQ(query).setMaxResults(100L).execute().getMessages();
        if (messages == null || messages.isEmpty()) {
            System.out.println("No messages found.");
            return;
        }
        System.out.println("Found " + messages.size() + " message(s):");
        List<Message> displayed = new ArrayList<>();
        List<String> categories = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            Message message = gmail.users().messages().get("me", messages.get(i).getId()).setFormat("metadata")
                    .setMetadataHeaders(List.of("From", "Subject", "Date")).execute();
            String subject = header(message, "Subject");
            String category;
            try { category = classifySubject(subject); }
            catch (Exception e) { category = "Unclassified (Ollama unavailable: " + e.getMessage() + ")"; }
            if (category.equals("Promotional") || category.equals("Purchase") || category.equals("Service Update") ||
                    category.equals("Personal") || category.equals("Work") || category.equals("Other")) {
                displayed.add(message);
                categories.add(category);
                System.out.printf("%d) [%s] %s | %s | %s%n", displayed.size(), category, header(message, "Date"),
                        header(message, "From"), subject);
            }
        }

        if (displayed.isEmpty()) {
            System.out.println("No messages were classified; nothing to select.");
            return;
        }

        System.out.println("Categories found: " + categories.stream().distinct().toList());
        System.out.print("Enter category names to move to Trash (comma-separated, e.g. Promotional,Other), or Enter to keep all: ");
        String selection = input.nextLine().trim();

        if (selection.isEmpty()) return;

        Set<String> chosen = new java.util.HashSet<>();

        for (String value : selection.split(",")) chosen.add(value.trim().toLowerCase(java.util.Locale.ROOT));

        Set<String> allowed = Set.of("promotional", "purchase", "service update", "personal", "work", "other");

        if (!allowed.containsAll(chosen)) {
            System.out.println("Unknown category. Use one or more categories shown above.");
            return;
        }

        List<Integer> selected = new ArrayList<>();
        for (int i = 0; i < categories.size(); i++)
            if (chosen.contains(categories.get(i).toLowerCase(java.util.Locale.ROOT))) selected.add(i);

        if (selected.isEmpty()) {
            System.out.println("No messages matched those categories.");
            return;
        }

        System.out.println("Selected " + selected.size() + " message(s) in " + selection + ".");
        System.out.print("This moves selected messages to Trash. Type DELETE to confirm: ");
        if (!input.nextLine().equals("DELETE")) {
            System.out.println("Cancelled.");
            return;
        }
        for (int index : selected) {
            gmail.users().messages().trash("me", displayed.get(index).getId()).execute();
            System.out.println("Moved message " + (index + 1) + " to Trash");
        }
    }

    private static Gmail gmailService() throws Exception {
        if (!Files.isRegularFile(CREDENTIALS)) {
            throw new IllegalStateException("Create a Google OAuth desktop app client and save its JSON as " + CREDENTIALS.toAbsolutePath());
        }
        NetHttpTransport transport = GoogleNetHttpTransport.newTrustedTransport();
        try (InputStream stream = Files.newInputStream(CREDENTIALS)) {
            GoogleClientSecrets secrets = GoogleClientSecrets.load(JSON, new InputStreamReader(stream));
            GoogleAuthorizationCodeFlow flow = new GoogleAuthorizationCodeFlow.Builder(transport, JSON, secrets,
                    Set.of(GmailScopes.GMAIL_MODIFY)).setDataStoreFactory(new FileDataStoreFactory(TOKENS.toFile()))
                    .setAccessType("offline")
                    .setApprovalPrompt("consent")
                    .build();
            Credential credential = new AuthorizationCodeInstalledApp(flow, new LocalServerReceiver()).authorize("user");
            return new Gmail.Builder(transport, JSON, credential).setApplicationName(APPLICATION_NAME).build();
        }
    }

    static String header(Message message, String name) {
        if (message.getPayload() == null || message.getPayload().getHeaders() == null) return "";
        return message.getPayload().getHeaders().stream().filter(h -> name.equalsIgnoreCase(h.getName()))
                .map(MessagePartHeader::getValue).findFirst().orElse("");
    }

    static int[] parseSelection(String selection, int messageCount) {
        if (selection == null || selection.isBlank()) return new int[0];
        String[] parts = selection.split(",");
        int[] indexes = new int[parts.length];
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        for (int i = 0; i < parts.length; i++) {
            final int number;
            try {
                number = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Enter message numbers separated by commas.", e);
            }
            if (number < 1 || number > messageCount)
                throw new IllegalArgumentException("Message number must be between 1 and " + messageCount + ".");
            if (!seen.add(number)) throw new IllegalArgumentException("Message " + number + " was selected more than once.");
            indexes[i] = number - 1;
        }
        return indexes;
    }

    static String classifySubject(String subject) throws Exception {
        String prompt = "Classify this email subject into exactly one category: Promotional, Purchase, Service Update, Personal, Work, or Other. " +
                "Return only JSON with a category field. Subject: " + (subject == null ? "" : subject);
        String body = JSON.toString(java.util.Map.of(
                "model", OLLAMA_MODEL,
                "messages", List.of(java.util.Map.of("role", "user", "content", prompt)),
                "stream", false,
                "format", java.util.Map.of("type", "object", "properties", java.util.Map.of("category", java.util.Map.of("type", "string", "enum", List.of("Promotional", "Purchase", "Service Update", "Personal", "Work", "Other"))), "required", List.of("category"))));
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:11434/api/chat"))
                .timeout(OLLAMA_TIMEOUT)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() / 100 != 2) throw new IllegalStateException("HTTP " + response.statusCode());
        var root = JSON.createJsonParser(response.body()).parse(java.util.Map.class);
        Object messageValue = root.get("message");

        if (!(messageValue instanceof java.util.Map<?, ?> message))
            throw new IllegalStateException("Ollama response is missing its message object.");
        Object content = message.get("content");

        if (!(content instanceof String json))
            throw new IllegalStateException("Ollama response is missing message content.");
        var classification = JSON.createJsonParser(json).parse(java.util.Map.class);
        Object category = classification.get("category");

        if (!(category instanceof String value) || value.isBlank())
            throw new IllegalStateException("Ollama returned no category.");
        return value;
    }
}
