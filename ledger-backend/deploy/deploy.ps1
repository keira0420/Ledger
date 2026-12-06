Set-Location C:\Ledger\ledger-backend\
git pull
Get-ScheduledTask -TaskName 'ledger-backend' | Stop-ScheduledTask
mvn clean
mvn compile
mvn package
Get-ScheduledTask -TaskName 'ledger-backend' | Start-ScheduledTask