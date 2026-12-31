// BACKEND: src/main/java/com/indocrm/indocrm/model/Call.java

package com.indocrm.indocrm.model;

import java.util.Date;
import java.util.List;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

@Document(collection = "calls")
public class Call {
    
    @Id
    private String id;
    
    private String direction;
    private Boolean incomingDispositionSaved;
    public String getDirection() { return direction; }
    public void setDirection(String direction) { this.direction = direction; }
    public Boolean getIncomingDispositionSaved() { return incomingDispositionSaved; }
    public void setIncomingDispositionSaved(Boolean saved) { this.incomingDispositionSaved = saved; }
    private String leadId;
    private String leadName;
    private String leadMobile;
    private String contactPerson;
    private String category;
    
    private String calledNumber;
    private String callerNumber;
    private String callMethod;
    private String callStatus;
    private String outcome;
    private String dispositionId;
    public String getDispositionId() { return dispositionId; }
    public void setDispositionId(String value) { dispositionId = value; }
    private Integer duration;
    private String notes;
    private String remarks;
    private String sentiment;
    private List<String> interestedIn;
    
    private List<ContactNumber> contactNumbers;
    private List<CallAttempt> attempts;
    
    private Date startedAt;
    private Date endedAt;
    private Date createdAt;
    private Date updatedAt;
    
    private String agentUsername;
    private String agentName;

    // id of the phone-bridge call request (LocalSimCallService) - lets the server save the final duration itself
    private String requestId;

    // true once LocalSimCallService wrote the final status + talk time itself. After that the
    // browser can no longer overwrite them (it used to turn answered calls into "no_answer").
    private Boolean serverFinalized;
    
    public Call() {}

    public Boolean getServerFinalized() { return serverFinalized; }
    public void setServerFinalized(Boolean serverFinalized) { this.serverFinalized = serverFinalized; }

    public String getRequestId() { return requestId; }
    public void setRequestId(String requestId) { this.requestId = requestId; }

    // Getters and Setters
    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    
    public String getLeadId() { return leadId; }
    public void setLeadId(String leadId) { this.leadId = leadId; }
    
    public String getLeadName() { return leadName; }
    public void setLeadName(String leadName) { this.leadName = leadName; }
    
    public String getLeadMobile() { return leadMobile; }
    public void setLeadMobile(String leadMobile) { this.leadMobile = leadMobile; }
    
    public String getContactPerson() { return contactPerson; }
    public void setContactPerson(String contactPerson) { this.contactPerson = contactPerson; }
    
    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }
    
    public String getCalledNumber() { return calledNumber; }
    public void setCalledNumber(String calledNumber) { this.calledNumber = calledNumber; }
    
    public String getCallerNumber() { return callerNumber; }
    public void setCallerNumber(String callerNumber) { this.callerNumber = callerNumber; }
    
    public String getCallMethod() { return callMethod; }
    public void setCallMethod(String callMethod) { this.callMethod = callMethod; }
    
    public String getCallStatus() { return callStatus; }
    public void setCallStatus(String callStatus) { this.callStatus = callStatus; }
    
    public String getOutcome() { return outcome; }
    public void setOutcome(String outcome) { this.outcome = outcome; }
    
    public Integer getDuration() { return duration; }
    public void setDuration(Integer duration) { this.duration = duration; }
    
    public String getNotes() { return notes; }
    public void setNotes(String notes) { this.notes = notes; }
    
    public String getRemarks() { return remarks; }
    public void setRemarks(String remarks) { this.remarks = remarks; }
    
    public String getSentiment() { return sentiment; }
    public void setSentiment(String sentiment) { this.sentiment = sentiment; }
    
    public List<String> getInterestedIn() { return interestedIn; }
    public void setInterestedIn(List<String> interestedIn) { this.interestedIn = interestedIn; }
    
    public List<ContactNumber> getContactNumbers() { return contactNumbers; }
    public void setContactNumbers(List<ContactNumber> contactNumbers) { this.contactNumbers = contactNumbers; }
    
    public List<CallAttempt> getAttempts() { return attempts; }
    public void setAttempts(List<CallAttempt> attempts) { this.attempts = attempts; }
    
    public Date getStartedAt() { return startedAt; }
    public void setStartedAt(Date startedAt) { this.startedAt = startedAt; }
    
    public Date getEndedAt() { return endedAt; }
    public void setEndedAt(Date endedAt) { this.endedAt = endedAt; }
    
    public Date getCreatedAt() { return createdAt; }
    public void setCreatedAt(Date createdAt) { this.createdAt = createdAt; }
    
    public Date getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Date updatedAt) { this.updatedAt = updatedAt; }
    
    public String getAgentUsername() { return agentUsername; }
    public void setAgentUsername(String agentUsername) { this.agentUsername = agentUsername; }
    
    public String getAgentName() { return agentName; }
    public void setAgentName(String agentName) { this.agentName = agentName; }
}

