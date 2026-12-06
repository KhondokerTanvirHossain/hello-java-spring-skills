package com.elioo.audit.adapter.in.controller;

import java.util.concurrent.Callable;

import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.context.request.async.CallableProcessingInterceptor;

/**
 * Gives back the export permit of a request that completes without its streaming body having run (GUIDE §17).
 * Spring MVC runs a {@code StreamingResponseBody} as a {@link Callable} under async processing, so this is the
 * hook it calls on every way the request ends: normally, on timeout, on error, and when the task executor
 * refused the task. The release is idempotent, so after a normal export (whose body already released) it does
 * nothing.
 */
class ExportPermitInterceptor implements CallableProcessingInterceptor {

    @Override
    public <T> void afterCompletion(NativeWebRequest request, Callable<T> task) {
        if (request.getAttribute(AuditSearchController.RELEASE_ATTRIBUTE, WebRequest.SCOPE_REQUEST) instanceof Runnable release) {
            release.run();
        }
    }
}
