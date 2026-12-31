package com.indocrm.indocrm.model;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

@Document(collection = "leads")
public class Lead {

    @Id
    private String id;

    @Indexed(unique = true)
    private String leadId;

    // Stable row identity for Excel synchronization. This is generated from
    // the source district + Excel row position, so duplicate mobile numbers
    // in the same Excel file remain separate leads.
    @Indexed
    private String excelRowKey;

    // ============== BASIC FIELDS ==============
    private String name;
    private String mobile;
    private String phoneNumber;
    // Canonical additional phone numbers beyond mobile + phoneNumber.
    private List<String> additionalMobiles = new ArrayList<>();
    private java.util.List<com.indocrm.indocrm.model.ContactNumber> namedContacts = new java.util.ArrayList<>();
    public java.util.List<com.indocrm.indocrm.model.ContactNumber> getNamedContacts() { return namedContacts; }
    public void setNamedContacts(java.util.List<com.indocrm.indocrm.model.ContactNumber> contacts) {
        namedContacts = contacts == null ? new java.util.ArrayList<>() : contacts;
    }
    private String email;
    private String category;
    private String campaign;
    private String status;
    // The legacy status remains available to older dashboards. These two axes
    // are persisted independently; changing reachability never erases sales progress.
    private String callOutcome;
    private String salesStage;
    private Date callOutcomeAt;
    private Date salesStageAt;
    private String assignedTo;
    private String source;
    private String lastContact;
    private String notes;
    private String district;
    private String area;
    private String uploadBatch;
    // File-order metadata stored on MongoDB rather than the browser.
    private java.util.List<String> excelColumns;
    private Integer excelRowNumber;
    private java.util.Date excelBatchAt;

    public java.util.List<String> getExcelColumns() { return excelColumns; }
    public void setExcelColumns(java.util.List<String> value) { excelColumns = value; }
    public Integer getExcelRowNumber() { return excelRowNumber; }
    public void setExcelRowNumber(Integer value) { excelRowNumber = value; }
    public java.util.Date getExcelBatchAt() { return excelBatchAt; }
    public void setExcelBatchAt(java.util.Date value) { excelBatchAt = value; }

    private String assignedDate;

    // ============== EXCEL SCHOOL FIELDS ==============
    private Integer slNo;
    private String school;
    private String schoolAddress;
    private String schoolCurrentLocation;

    // Telecalling Updates
    private String noNumber;
    private String notExistNumber;
    private String notAnswering;
    private String totalNumberOfAnswering;
    private String afternoonCallFollowup;
    private String conveyForHeadOffice;

    // Marketing Team Update
    private String alreadySoftwareUsers;
    private String shareProfile;
    private String tcNextRefollowupDate;
    private String meNextVisitDate;
    private String fiftyPercentSubscription;
    private String newSchoolFound;
    private String demoScheduling;
    private String acceptedSubscription;
    private String rejected;
    private String schoolClosed;
    private String numberOfNoNeed;
    private String cmoVisitWithMarketingExecutive;
    private String nextAcademyYearFollowup;
    private String icInstalled;
    private String appointmentSecured;
    private String directVisit;

    // Direct Visit - UP Updates
    private String up1;
    private String up2;
    private String up3;
    private String up4;
    private String up5;

    // ============== NEW FIELD: Full list of updates ==============
    private List<String> updates = new ArrayList<>();

    // ============== AUDIT ==============
    @CreatedDate
    private Date createdAt;

    @LastModifiedDate
    private Date updatedAt;

    private CallHistory callHistory;

    // Complete normalized/raw Excel snapshot and immutable audit trail.
    private java.util.Map<String, Object> excelData;
    private java.util.List<LeadActivity> activityHistory = new java.util.ArrayList<>();

    // ============== GETTERS & SETTERS ==============

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getLeadId() { return leadId; }
    public void setLeadId(String leadId) { this.leadId = leadId; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getMobile() { return mobile; }
    public void setMobile(String mobile) { this.mobile = mobile; }

    public String getPhoneNumber() { return phoneNumber; }
    public List<String> getAdditionalMobiles() { return additionalMobiles; }
    public void setAdditionalMobiles(List<String> additionalMobiles) { this.additionalMobiles = additionalMobiles == null ? new ArrayList<>() : additionalMobiles; }
    public void setPhoneNumber(String phoneNumber) {
        this.phoneNumber = phoneNumber;
        if (this.mobile == null || this.mobile.isEmpty()) {
            this.mobile = phoneNumber;
        }
    }

    public String getEmail() { return email; }
    public void setEmail(String email) { this.email = email; }

    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }

    public String getCampaign() { return campaign; }
    public void setCampaign(String campaign) { this.campaign = campaign; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getCallOutcome() { return callOutcome; }
    public void setCallOutcome(String value) { this.callOutcome = value; }
    public String getSalesStage() { return salesStage; }
    public void setSalesStage(String value) { this.salesStage = value; }
    public Date getCallOutcomeAt() { return callOutcomeAt; }
    public void setCallOutcomeAt(Date value) { this.callOutcomeAt = value; }
    public Date getSalesStageAt() { return salesStageAt; }
    public void setSalesStageAt(Date value) { this.salesStageAt = value; }

    public String getAssignedTo() { return assignedTo; }
    public void setAssignedTo(String assignedTo) { this.assignedTo = assignedTo; }

    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }

    public String getLastContact() { return lastContact; }
    public void setLastContact(String lastContact) { this.lastContact = lastContact; }

    public String getNotes() { return notes; }
    public void setNotes(String notes) { this.notes = notes; }

    public String getDistrict() { return district; }
    public void setDistrict(String district) { this.district = district; }

    public String getArea() { return area; }
    public void setArea(String area) { this.area = area; }

    public String getUploadBatch() { return uploadBatch; }
    public void setUploadBatch(String uploadBatch) { this.uploadBatch = uploadBatch; }

    public String getAssignedDate() { return assignedDate; }
    public void setAssignedDate(String assignedDate) { this.assignedDate = assignedDate; }

    public Integer getSlNo() { return slNo; }
    public void setSlNo(Integer slNo) { this.slNo = slNo; }

    public String getSchool() { return school; }
    public void setSchool(String school) { this.school = school; }

    public String getSchoolAddress() { return schoolAddress; }
    public void setSchoolAddress(String schoolAddress) { this.schoolAddress = schoolAddress; }

    public String getSchoolCurrentLocation() { return schoolCurrentLocation; }
    public void setSchoolCurrentLocation(String schoolCurrentLocation) { this.schoolCurrentLocation = schoolCurrentLocation; }

    public String getNoNumber() { return noNumber; }
    public void setNoNumber(String noNumber) { this.noNumber = noNumber; }

    public String getNotExistNumber() { return notExistNumber; }
    public void setNotExistNumber(String notExistNumber) { this.notExistNumber = notExistNumber; }

    public String getNotAnswering() { return notAnswering; }
    public void setNotAnswering(String notAnswering) { this.notAnswering = notAnswering; }

    public String getTotalNumberOfAnswering() { return totalNumberOfAnswering; }
    public void setTotalNumberOfAnswering(String totalNumberOfAnswering) { this.totalNumberOfAnswering = totalNumberOfAnswering; }

    public String getAfternoonCallFollowup() { return afternoonCallFollowup; }
    public void setAfternoonCallFollowup(String afternoonCallFollowup) { this.afternoonCallFollowup = afternoonCallFollowup; }

    public String getConveyForHeadOffice() { return conveyForHeadOffice; }
    public void setConveyForHeadOffice(String conveyForHeadOffice) { this.conveyForHeadOffice = conveyForHeadOffice; }

    public String getAlreadySoftwareUsers() { return alreadySoftwareUsers; }
    public void setAlreadySoftwareUsers(String alreadySoftwareUsers) { this.alreadySoftwareUsers = alreadySoftwareUsers; }

    public String getShareProfile() { return shareProfile; }
    public void setShareProfile(String shareProfile) { this.shareProfile = shareProfile; }

    public String getTcNextRefollowupDate() { return tcNextRefollowupDate; }
    public void setTcNextRefollowupDate(String tcNextRefollowupDate) { this.tcNextRefollowupDate = tcNextRefollowupDate; }

    public String getMeNextVisitDate() { return meNextVisitDate; }
    public void setMeNextVisitDate(String meNextVisitDate) { this.meNextVisitDate = meNextVisitDate; }

    public String getFiftyPercentSubscription() { return fiftyPercentSubscription; }
    public void setFiftyPercentSubscription(String fiftyPercentSubscription) { this.fiftyPercentSubscription = fiftyPercentSubscription; }

    public String getNewSchoolFound() { return newSchoolFound; }
    public void setNewSchoolFound(String newSchoolFound) { this.newSchoolFound = newSchoolFound; }

    public String getDemoScheduling() { return demoScheduling; }
    public void setDemoScheduling(String demoScheduling) { this.demoScheduling = demoScheduling; }

    public String getAcceptedSubscription() { return acceptedSubscription; }
    public void setAcceptedSubscription(String acceptedSubscription) { this.acceptedSubscription = acceptedSubscription; }

    public String getRejected() { return rejected; }
    public void setRejected(String rejected) { this.rejected = rejected; }

    public String getSchoolClosed() { return schoolClosed; }
    public void setSchoolClosed(String schoolClosed) { this.schoolClosed = schoolClosed; }

    public String getNumberOfNoNeed() { return numberOfNoNeed; }
    public void setNumberOfNoNeed(String numberOfNoNeed) { this.numberOfNoNeed = numberOfNoNeed; }

    public String getCmoVisitWithMarketingExecutive() { return cmoVisitWithMarketingExecutive; }
    public void setCmoVisitWithMarketingExecutive(String cmoVisitWithMarketingExecutive) { this.cmoVisitWithMarketingExecutive = cmoVisitWithMarketingExecutive; }

    public String getNextAcademyYearFollowup() { return nextAcademyYearFollowup; }
    public void setNextAcademyYearFollowup(String nextAcademyYearFollowup) { this.nextAcademyYearFollowup = nextAcademyYearFollowup; }

    public String getIcInstalled() { return icInstalled; }
    public void setIcInstalled(String icInstalled) { this.icInstalled = icInstalled; }

    public String getAppointmentSecured() { return appointmentSecured; }
    public void setAppointmentSecured(String appointmentSecured) { this.appointmentSecured = appointmentSecured; }

    public String getDirectVisit() { return directVisit; }
    public void setDirectVisit(String directVisit) { this.directVisit = directVisit; }

    public String getUp1() { return up1; }
    public void setUp1(String up1) { this.up1 = up1; }

    public String getUp2() { return up2; }
    public void setUp2(String up2) { this.up2 = up2; }

    public String getUp3() { return up3; }
    public void setUp3(String up3) { this.up3 = up3; }

    public String getUp4() { return up4; }
    public void setUp4(String up4) { this.up4 = up4; }

    public String getUp5() { return up5; }
    public void setUp5(String up5) { this.up5 = up5; }

    // ============== NEW GETTER/SETTER ==============
    public List<String> getUpdates() { return updates; }
    public void setUpdates(List<String> updates) { this.updates = updates; }

    public Date getCreatedAt() { return createdAt; }
    public void setCreatedAt(Date createdAt) { this.createdAt = createdAt; }

    public Date getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Date updatedAt) { this.updatedAt = updatedAt; }

    public CallHistory getCallHistory() { return callHistory; }
    public void setCallHistory(CallHistory callHistory) { this.callHistory = callHistory; }
    public java.util.Map<String, Object> getExcelData() { return excelData; }
    public void setExcelData(java.util.Map<String, Object> excelData) { this.excelData = excelData; }

    public java.util.List<LeadActivity> getActivityHistory() { return activityHistory; }
    public void setActivityHistory(java.util.List<LeadActivity> activityHistory) { this.activityHistory = activityHistory; }

}