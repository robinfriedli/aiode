package net.robinfriedli.aiode.entities;

public enum FilebrokerTransferStatus {
    COMPLETED("Completed"),
    ALREADY_EXISTS("Completed (already exists)"),
    PENDING("Pending"),
    IN_PROGRESS("In progress"),
    FAILED_RETRY("Failed (going to retry)"),
    FAILED("Failed");

    private final String display;

    FilebrokerTransferStatus(String display) {
        this.display = display;
    }

    public String getDisplay() {
        return display;
    }
}
