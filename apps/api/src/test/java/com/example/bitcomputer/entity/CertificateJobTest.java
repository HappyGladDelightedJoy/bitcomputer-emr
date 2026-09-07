package com.example.bitcomputer.entity;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CertificateJobTest {

    @Test
    void newJobStartsPendingWithTimestamps() {
        CertificateJob job = new CertificateJob();
        job.setJobId("j-1");
        job.setRequestedBy("doctor1");
        job.onCreate();

        assertThat(job.getStatus()).isEqualTo(CertificateJobStatus.PENDING);
        assertThat(job.getCreatedAt()).isNotNull();
        assertThat(job.getUpdatedAt()).isEqualTo(job.getCreatedAt());
        assertThat(job.getHistoryId()).isNull();
    }

    @Test
    void onUpdateBumpsUpdatedAtOnly() throws InterruptedException {
        CertificateJob job = new CertificateJob();
        job.onCreate();
        Thread.sleep(2);
        job.onUpdate();
        assertThat(job.getUpdatedAt()).isAfter(job.getCreatedAt());
    }
}
