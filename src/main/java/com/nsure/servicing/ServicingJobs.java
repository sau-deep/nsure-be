package com.nsure.servicing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Daily policy servicing (NS-IL04-005, NS-IL03-005, Nsure 08): age reviews and cessation tasks raised ahead of time,
 * dependants past their cessation age ceased, contractual benefits that have fallen due raised for assessment, then the
 * effective-date work (renewal proposals and reminders, approved renewals, scheduled endorsements and group renewals
 * on their date) and finally cover ended at the term for policies that were not renewed. The job-run registry holds
 * the run lock and history; each unit of due work is idempotent by its own key (see {@link DueWorkRunner}).
 */
@Component
public class ServicingJobs {

    private static final Logger LOG = LoggerFactory.getLogger(ServicingJobs.class);

    private final ServicingService servicing;
    private final DueWorkRunner due;

    public ServicingJobs(ServicingService servicing, DueWorkRunner due) {
        this.servicing = servicing;
        this.due = due;
    }

    @Scheduled(cron = "${nsure.servicing.review-cron:0 35 1 * * *}")
    public void daily() {
        ServicingViews.RunResult reviews = servicing.runLifeReviews("system");
        ServicingViews.RunResult benefits = servicing.runBenefits("system");
        ServicingViews.DueRun work = due.run("system");
        ServicingViews.RunResult ended = servicing.endCoverAtTerm("system");
        if (ended.created() > 0) {
            LOG.info("servicing: cover ended at term on {}", ended.refs());
        }
        if (reviews.created() > 0 || benefits.created() > 0) {
            LOG.info("servicing: {} life review item(s) {}, {} benefit(s) due {}", reviews.created(), reviews.refs(),
                    benefits.created(), benefits.refs());
        }
        if (work.failed() > 0) {
            LOG.warn("servicing: {} unit(s) of due work need attention {}", work.failed(), work.refs());
        }
    }
}
