package com.elioo.audit.tenant;

/** An export's object is already there: an export never replaces one (R5). The message is the key, never a path of the host. */
public class ExportExistsException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ExportExistsException(String key) {
        super("the export " + key + " exists already");
    }
}
