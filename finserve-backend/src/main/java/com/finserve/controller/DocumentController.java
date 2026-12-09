package com.finserve.controller;

import com.finserve.dto.ApiResponse;
import com.finserve.dto.DocumentDTO;
import com.finserve.model.DocumentType;
import com.finserve.security.FinServeUserPrincipal;
import com.finserve.service.DocumentService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

@RestController
@RequestMapping("/api/loans/{loanId}/documents")
public class DocumentController {

    private final DocumentService documentService;

    public DocumentController(DocumentService documentService) {
        this.documentService = documentService;
    }

    @PostMapping
    public ResponseEntity<ApiResponse<DocumentDTO>> uploadDocument(
            @PathVariable Long loanId,
            @AuthenticationPrincipal FinServeUserPrincipal principal,
            @RequestParam("type") DocumentType type,
            @RequestParam("file") MultipartFile file) {

        DocumentDTO document = documentService.uploadDocument(loanId, principal.getId(), principal.getRole(), type, file);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.success("Document uploaded successfully", document));
    }

    @GetMapping
    public ResponseEntity<ApiResponse<List<DocumentDTO>>> getDocuments(
            @PathVariable Long loanId,
            @AuthenticationPrincipal FinServeUserPrincipal principal) {

        List<DocumentDTO> documents = documentService.getDocumentsForLoan(loanId, principal.getId(), principal.getRole());
        return ResponseEntity.ok(ApiResponse.success("Documents retrieved successfully", documents));
    }
}
