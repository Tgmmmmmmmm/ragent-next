package dev.ragent.next.knowledge;

import java.util.UUID;

import dev.ragent.next.identity.AccountPrincipal;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/knowledge-bases")
public class KnowledgeController {

	private final KnowledgeService knowledge;
	private final KnowledgeSearchService search;

	public KnowledgeController(KnowledgeService knowledge, KnowledgeSearchService search) {
		this.knowledge = knowledge;
		this.search = search;
	}

	@PostMapping
	ResponseEntity<KnowledgeBaseView> create(@AuthenticationPrincipal AccountPrincipal account,
			@RequestBody KnowledgeBaseRequest request) {
		return ResponseEntity.status(HttpStatus.CREATED)
			.body(knowledge.create(account.id(), request.name()));
	}

	@GetMapping
	PageResult<KnowledgeBaseView> list(@AuthenticationPrincipal AccountPrincipal account,
			@RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "20") int size) {
		return knowledge.list(account.id(), page, size);
	}

	@GetMapping("/{knowledgeBaseId}")
	KnowledgeBaseView get(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID knowledgeBaseId) {
		return knowledge.get(account.id(), knowledgeBaseId);
	}

	@PatchMapping("/{knowledgeBaseId}")
	KnowledgeBaseView rename(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID knowledgeBaseId, @RequestBody KnowledgeBaseRequest request) {
		return knowledge.rename(account.id(), knowledgeBaseId, request.name());
	}

	@DeleteMapping("/{knowledgeBaseId}")
	ResponseEntity<Void> delete(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID knowledgeBaseId) {
		knowledge.delete(account.id(), knowledgeBaseId);
		return ResponseEntity.noContent().build();
	}

	@PostMapping(path = "/{knowledgeBaseId}/documents",
			consumes = { MediaType.TEXT_PLAIN_VALUE, "text/markdown" })
	ResponseEntity<DocumentView> upload(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID knowledgeBaseId,
			@RequestParam("filename") String filename,
			@RequestBody(required = false) byte[] content) {
		return ResponseEntity.status(HttpStatus.CREATED)
			.body(knowledge.upload(account.id(), knowledgeBaseId, filename, content));
	}

	@GetMapping("/{knowledgeBaseId}/documents")
	PageResult<DocumentView> documents(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID knowledgeBaseId,
			@RequestParam(defaultValue = "0") int page,
			@RequestParam(defaultValue = "20") int size) {
		return knowledge.documents(account.id(), knowledgeBaseId, page, size);
	}

	@PutMapping(path = "/{knowledgeBaseId}/documents/{documentId}/content",
			consumes = { MediaType.TEXT_PLAIN_VALUE, "text/markdown" })
	DocumentView replace(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID knowledgeBaseId, @PathVariable UUID documentId,
			@RequestParam("filename") String filename,
			@RequestBody(required = false) byte[] content) {
		return knowledge.replace(account.id(), knowledgeBaseId, documentId, filename, content);
	}

	@PostMapping("/{knowledgeBaseId}/documents/{documentId}/ingestion")
	DocumentView retryIngestion(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID knowledgeBaseId, @PathVariable UUID documentId) {
		return knowledge.retryIngestion(account.id(), knowledgeBaseId, documentId);
	}

	@PostMapping(path = "/{knowledgeBaseId}/search", consumes = MediaType.APPLICATION_JSON_VALUE)
	java.util.List<KnowledgeSearchHit> search(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID knowledgeBaseId, @RequestBody KnowledgeSearchRequest request) {
		return search.search(account.id(), knowledgeBaseId, request);
	}

	@GetMapping("/{knowledgeBaseId}/documents/{documentId}")
	DocumentView document(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID knowledgeBaseId, @PathVariable UUID documentId) {
		return knowledge.document(account.id(), knowledgeBaseId, documentId);
	}

	@GetMapping("/{knowledgeBaseId}/documents/{documentId}/source")
	ResponseEntity<byte[]> source(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID knowledgeBaseId, @PathVariable UUID documentId) {
		KnowledgeSource source = knowledge.source(account.id(), knowledgeBaseId, documentId);
		return ResponseEntity.ok()
			.contentType(MediaType.TEXT_PLAIN)
			.header(HttpHeaders.CONTENT_DISPOSITION,
					"inline; filename=\"document.txt\"")
			.body(source.bytes());
	}

	@DeleteMapping("/{knowledgeBaseId}/documents/{documentId}")
	ResponseEntity<Void> deleteDocument(@AuthenticationPrincipal AccountPrincipal account,
			@PathVariable UUID knowledgeBaseId, @PathVariable UUID documentId) {
		knowledge.deleteDocument(account.id(), knowledgeBaseId, documentId);
		return ResponseEntity.noContent().build();
	}

}
